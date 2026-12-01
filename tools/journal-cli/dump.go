// `journal-cli dump` — 레코드를 사람이 읽을 수 있게 출력한다.
// 작업 문서: docs/plan/tasks/C1.md §3 (offset·시간 범위 지정, 필드 선택)
//
// # 왜 여기가 조심스러운가
//
// 출력하는 값은 **장비에서 받은 로그**다. 공격자가 내용을 고를 수 있으므로
// 그대로 터미널에 흘리면 줄바꿈으로 출력을 위조하거나 ANSI 이스케이프로
// 터미널을 조작할 수 있다. 모든 값은 escapeText를 거친다
// (docs/coding-rules.md §3.2 로그 출력).
//
// raw 바이트와 문자열 필드는 개인정보(사용자 ID, 메일, URL, 파일명)를 담는다
// (docs/coding-rules.md §3.5). 그래서 raw는 **-raw를 줘야** 나오고, 기본
// 출력은 헤더와 필드 요약이다.
package main

import (
	"context"
	"encoding/hex"
	"flag"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// dumpConsumer는 dump가 쓰는 소비자 이름이다.
//
// 실제 소비자(store, archive, ...)의 offset 파일을 건드리면 **운영 중인 소비자의
// 위치를 옮긴다.** 그래서 dump는 자기 이름을 쓰고, 아래에서 Commit을 절대
// 부르지 않으므로 이 이름의 offset 파일도 만들지 않는다.
const dumpConsumer = "journal-cli-dump"

func cmdDump(args []string, stdout, stderr io.Writer) (err error) {
	fs := flag.NewFlagSet("dump", flag.ContinueOnError)
	var sf streamFlags
	sf.register(fs)
	fromOffset := fs.Uint64("from-offset", 0, "이 offset부터 읽는다 (기본: 가장 오래된 것)")
	toOffset := fs.Uint64("to-offset", 0, "이 offset까지 읽는다(포함). 0이면 제한 없음")
	fromTime := fs.String("from-time", "", "이 시각 이후부터 읽는다 (RFC3339 또는 epoch 마이크로초)")
	toTime := fs.String("to-time", "", "이 시각까지 읽는다(포함)")
	limit := fs.Int("limit", 20, "출력할 최대 레코드 수. 0이면 제한 없음")
	fieldList := fs.String("fields", "", "보여줄 field_id 목록(쉼표 구분). 비우면 전부")
	showRaw := fs.Bool("raw", false, "원본 바이트를 함께 보여준다(개인정보가 들어 있을 수 있다)")
	rawHex := fs.Bool("raw-hex", false, "-raw를 16진수로 보여준다")
	maxText := fs.Int("max-text", maxTextRunes, "한 값에서 출력할 최대 문자 수")
	if err = parse(fs, args, stderr); err != nil {
		return err
	}
	cfg, err := sf.config(stderr)
	if err != nil {
		return err
	}

	filter, err := newDumpFilter(*fromOffset, *toOffset, *fromTime, *toTime, *fieldList)
	if err != nil {
		return err
	}

	reader, err := journal.OpenReader(cfg, journal.ReaderConfig{
		Consumer: dumpConsumer,
		Start:    journal.StartEarliest,
	})
	if err != nil {
		return err
	}
	// 읽기만 한다. Close는 커밋하지 않으므로 소비자 위치를 남기지 않는다
	// (journal.Reader의 계약). 그래도 Close 오류는 삼키지 않는다 — 이미 다른
	// 오류로 돌아가는 중이면 그 오류를 덮지 않고, 아니면 이것을 돌려준다.
	defer func() {
		if cerr := reader.Close(); cerr != nil && err == nil {
			err = cerr
		}
	}()

	if err = filter.seek(reader); err != nil {
		return err
	}

	out := newPrinter(stdout)
	printed, err := dumpRecords(reader, filter, out, dumpOptions{
		limit:   *limit,
		showRaw: *showRaw,
		rawHex:  *rawHex,
		maxText: *maxText,
	})
	if err != nil {
		return err
	}
	out.printf("\n레코드 %d건\n", printed)
	if skipped := reader.SkippedRecords(); skipped > 0 {
		// 손상으로 건너뛴 레코드는 조용히 넘기지 않는다 (segment-format.md §6).
		out.printf("record_crc32c 불일치로 건너뛴 레코드 %d건이 있다\n", skipped)
	}
	return out.flush()
}

type dumpOptions struct {
	limit   int
	showRaw bool
	rawHex  bool
	maxText int
}

// dumpFilter는 offset·시간 범위와 필드 선택이다.
type dumpFilter struct {
	fromOffset    uint64
	hasFromOffset bool
	toOffset      uint64
	hasToOffset   bool
	fromTimeUS    int64
	hasFromTime   bool
	toTimeUS      int64
	hasToTime     bool
	// fields가 비어 있지 않으면 그 field_id만 보여준다.
	fields map[uint32]bool
}

func newDumpFilter(fromOffset, toOffset uint64, fromTime, toTime, fieldList string) (*dumpFilter, error) {
	f := &dumpFilter{
		fromOffset:    fromOffset,
		hasFromOffset: fromOffset > 0,
		toOffset:      toOffset,
		hasToOffset:   toOffset > 0,
	}
	if fromTime != "" {
		us, err := parseTimeUS(fromTime)
		if err != nil {
			return nil, usagef("-from-time: %v", err)
		}
		f.fromTimeUS, f.hasFromTime = us, true
	}
	if toTime != "" {
		us, err := parseTimeUS(toTime)
		if err != nil {
			return nil, usagef("-to-time: %v", err)
		}
		f.toTimeUS, f.hasToTime = us, true
	}
	if f.hasFromOffset && f.hasToOffset && f.fromOffset > f.toOffset {
		return nil, usagef("-from-offset(%d)이 -to-offset(%d)보다 크다", f.fromOffset, f.toOffset)
	}
	if f.hasFromTime && f.hasToTime && f.fromTimeUS > f.toTimeUS {
		return nil, usagef("-from-time이 -to-time보다 늦다")
	}
	if fieldList != "" {
		fields, err := parseFieldIDs(fieldList)
		if err != nil {
			return nil, err
		}
		f.fields = fields
	}
	return f, nil
}

// parseFieldIDs는 "10,20,30"을 field_id 집합으로 바꾼다.
// 0은 "미지정"이므로 쓰지 않는다 (record.proto의 Field 주석).
func parseFieldIDs(list string) (map[uint32]bool, error) {
	fields := make(map[uint32]bool)
	for _, part := range strings.Split(list, ",") {
		trimmed := strings.TrimSpace(part)
		if trimmed == "" {
			continue
		}
		id, err := strconv.ParseUint(trimmed, 10, 32)
		if err != nil {
			return nil, usagef("-fields: field_id %q를 해석할 수 없다", trimmed)
		}
		if id == 0 {
			return nil, usagef("-fields: 0은 미지정이므로 쓰지 않는다 (record.proto)")
		}
		fields[uint32(id)] = true
	}
	if len(fields) == 0 {
		return nil, usagef("-fields에 쓸 수 있는 field_id가 없다")
	}
	return fields, nil
}

// seek은 시작 위치를 정한다.
//
// 시간과 offset을 함께 주면 **늦은 쪽**에서 시작한다. 둘 다 "여기서부터"라는
// 뜻이므로 둘을 모두 만족하는 첫 지점이 맞다.
func (f *dumpFilter) seek(reader *journal.StreamReader) error {
	if f.hasFromTime {
		if err := reader.SeekToTime(f.fromTimeUS); err != nil {
			return err
		}
	}
	if f.hasFromOffset {
		// 시간으로 간 자리가 이미 더 뒤면 뒤로 돌리지 않는다.
		if !f.hasFromTime || reader.Offset() < f.fromOffset {
			if err := reader.SeekToOffset(f.fromOffset); err != nil {
				return err
			}
		}
	}
	return nil
}

// stop은 범위의 끝을 지났는지 본다. 지났으면 더 읽지 않는다.
func (f *dumpFilter) stop(offset uint64) bool {
	return f.hasToOffset && offset > f.toOffset
}

// skip은 이 레코드를 건너뛸지 본다.
//
// 시간은 레코드마다 판정한다. 블록의 min/max가 겹칠 수 있고 레코드가 시간순으로
// 정렬되어 있다고 가정하지 않기 때문이다 (segment-format.md §4.2, §5.1).
func (f *dumpFilter) skip(eventTimeUS int64) bool {
	if f.hasFromTime && eventTimeUS < f.fromTimeUS {
		return true
	}
	if f.hasToTime && eventTimeUS > f.toTimeUS {
		return true
	}
	return false
}

// dumpReadTimeout은 Next 하나가 걸릴 수 있는 최대 시간이다.
//
// 막다른 길 방지용이다. 아래 루프는 Lag이 0이 아닐 때만 Next를 부르므로 정상
// 상태에서는 기다리지 않는다. head가 "레코드가 있다"고 하는데 읽어낼 수 없는
// 어긋난 상태에서 CLI가 영원히 멈추지 않게 하는 것이 목적이다.
const dumpReadTimeout = 10 * time.Second

// dumpRecords는 범위에 드는 레코드를 출력하고 출력한 건수를 돌려준다.
//
// head까지만 읽고 새 레코드를 기다리지 않는다. dump는 따라가는 도구가 아니라
// 들여다보는 도구다. 그 판정을 **Lag으로** 한다 — 0이면 head까지 다 읽었다.
// 기다리지 않는 것을 "끝난 ctx"로 흉내 내면 안 된다: Next는 레코드를 꺼내기
// 전에 ctx를 먼저 보기 때문에 한 건도 읽지 못한다.
func dumpRecords(reader *journal.StreamReader, filter *dumpFilter, out *printer, opts dumpOptions) (int, error) {
	ctx, cancel := context.WithTimeout(context.Background(), dumpReadTimeout)
	defer cancel()

	printed := 0
	for opts.limit == 0 || printed < opts.limit {
		lag, _, err := reader.Lag()
		if err != nil {
			return printed, err
		}
		if lag == 0 {
			// head까지 다 읽었다. 정상 종료다.
			break
		}
		ok, err := reader.Next(ctx)
		if err != nil {
			return printed, err
		}
		if !ok {
			break
		}
		offset := reader.Offset()
		if filter.stop(offset) {
			break
		}
		if filter.skip(reader.EventTimeUS()) {
			continue
		}
		record, err := reader.Record()
		if err != nil {
			// 레코드 하나가 깨져도 멈추지 않는다. 그 건만 알리고 넘어간다
			// (segment-format.md §6: 깨진 입력은 일상이다).
			out.printf("offset %d: 레코드를 해석할 수 없다: %s\n",
				offset, escapeText([]byte(err.Error()), opts.maxText))
			continue
		}
		printRecord(out, offset, record, filter, opts)
		printed++
	}
	return printed, nil
}

// printRecord는 레코드 하나를 출력한다. 모든 값이 escapeText를 거친다.
func printRecord(out *printer, offset uint64, record *journal.Record, filter *dumpFilter, opts dumpOptions) {
	out.printf("offset=%d event_time=%s recv_time=%s\n",
		offset, formatTimeUS(record.EventTimeUs), formatTimeUS(record.RecvTimeUs))
	out.printf("  tenant=%d site=%d device=%d device_type=%d module=%d schema_version=%d flags=%s\n",
		record.TenantId, record.SiteId, record.DeviceId, record.DeviceType,
		record.ModuleId, record.SchemaVersion, formatFlags(record.Flags))

	for _, field := range record.Fields {
		if filter.fields != nil && !filter.fields[field.FieldId] {
			continue
		}
		out.printf("  field %d: %s\n", field.FieldId, formatFieldValue(field, opts.maxText))
	}

	if opts.showRaw && len(record.Raw) > 0 {
		if opts.rawHex {
			out.printf("  raw(%d바이트, hex): %s\n", len(record.Raw), hexPreview(record.Raw, opts.maxText))
		} else {
			out.printf("  raw(%d바이트): %s\n", len(record.Raw), escapeText(record.Raw, opts.maxText))
		}
	}
}

// hexPreview는 raw를 16진수로 보여준다. 상한을 넘으면 자른 사실을 적는다.
func hexPreview(b []byte, limit int) string {
	if limit > 0 && len(b) > limit {
		return hex.EncodeToString(b[:limit]) + fmt.Sprintf("...(+%d바이트)", len(b)-limit)
	}
	return hex.EncodeToString(b)
}

// formatFieldValue는 Field의 oneof 값을 사람이 읽는 꼴로 바꾼다.
//
// 타입 대응은 spec/journal/record.proto의 Field 주석과 같다.
// 값이 없는 Field(oneof 미설정)는 형식 위반이지만 죽지 않고 그대로 알린다.
func formatFieldValue(field *journal.Field, maxText int) string {
	switch value := field.Value.(type) {
	case *journalv1alpha1.Field_Str:
		return "str " + quoteText(value.Str, maxText)
	case *journalv1alpha1.Field_I64:
		return "i64 " + strconv.FormatInt(value.I64, 10)
	case *journalv1alpha1.Field_F64:
		return "f64 " + strconv.FormatFloat(value.F64, 'g', -1, 64)
	case *journalv1alpha1.Field_B:
		return "b " + strconv.FormatBool(value.B)
	case *journalv1alpha1.Field_Ip:
		return "ip " + formatIP(value.Ip)
	case *journalv1alpha1.Field_TsUs:
		return "ts_us " + formatTimeUS(value.TsUs)
	case *journalv1alpha1.Field_StrList:
		return "str_list " + formatStringList(value.StrList.GetValues(), maxText)
	case *journalv1alpha1.Field_I64List:
		return "i64_list " + formatInt64List(value.I64List.GetValues())
	case nil:
		return "(값 없음 — 형식 위반이다. 값이 없는 필드는 Field를 담지 않는다)"
	default:
		// 이 저장소의 proto를 알지만 상대가 더 새로운 형식일 수 있다.
		// 모르는 것을 조용히 버리지 않는다.
		return fmt.Sprintf("(모르는 값 종류 %T — 더 새로운 record.proto일 수 있다)", value)
	}
}

// formatIP는 ip 바이트를 주소 문자열로 바꾼다.
//
// IPv4는 4바이트, IPv6는 16바이트다. 다른 길이는 형식 위반이므로
// (record.proto의 ip 주석) 추측하지 않고 길이를 드러낸다.
func formatIP(b []byte) string {
	switch len(b) {
	case net.IPv4len, net.IPv6len:
		return net.IP(b).String()
	default:
		return fmt.Sprintf("(형식 위반: %d바이트. 4 또는 16이어야 한다) %s",
			len(b), hex.EncodeToString(b))
	}
}

func formatStringList(values []string, maxText int) string {
	var sb strings.Builder
	sb.WriteByte('[')
	for i, v := range values {
		if i > 0 {
			sb.WriteString(", ")
		}
		sb.WriteString(quoteText(v, maxText))
	}
	sb.WriteByte(']')
	return sb.String()
}

func formatInt64List(values []int64) string {
	var sb strings.Builder
	sb.WriteByte('[')
	for i, v := range values {
		if i > 0 {
			sb.WriteString(", ")
		}
		sb.WriteString(strconv.FormatInt(v, 10))
	}
	sb.WriteByte(']')
	return sb.String()
}

// quoteText는 문자열 값을 따옴표로 감싸고 이스케이프한다.
// 따옴표를 두는 이유: 공백만 있는 값과 빈 값을 구분해서 보여준다.
func quoteText(s string, maxText int) string {
	return `"` + escapeText([]byte(s), maxText) + `"`
}

// flagNames는 JournalRecord.flags 비트의 이름이다 (record.proto의 Flag 열거).
var flagNames = []struct {
	bit  uint32
	name string
}{
	{uint32(journalv1alpha1.Flag_FLAG_SKIP_STORE), "SKIP_STORE"},
	{uint32(journalv1alpha1.Flag_FLAG_SKIP_ARCHIVE), "SKIP_ARCHIVE"},
	{uint32(journalv1alpha1.Flag_FLAG_SKIP_FORWARD), "SKIP_FORWARD"},
	{uint32(journalv1alpha1.Flag_FLAG_PARSE_PARTIAL), "PARSE_PARTIAL"},
	{uint32(journalv1alpha1.Flag_FLAG_PARSE_FAILED), "PARSE_FAILED"},
	{uint32(journalv1alpha1.Flag_FLAG_RAW_TRUNCATED), "RAW_TRUNCATED"},
	{uint32(journalv1alpha1.Flag_FLAG_DEVICE_UNKNOWN), "DEVICE_UNKNOWN"},
	{uint32(journalv1alpha1.Flag_FLAG_SYNTHETIC), "SYNTHETIC"},
}

// formatFlags는 flags 비트를 이름으로 바꾼다.
//
// 모르는 비트는 **버리지 않고** 16진수로 남긴다. 예약 비트(16~31)에 값이
// 들어 있으면 상대 구현이 규칙을 어긴 것이므로 보여야 한다 (record.proto).
func formatFlags(flags uint32) string {
	if flags == 0 {
		return "0"
	}
	var names []string
	remaining := flags
	for _, f := range flagNames {
		if flags&f.bit != 0 {
			names = append(names, f.name)
			remaining &^= f.bit
		}
	}
	if remaining != 0 {
		names = append(names, fmt.Sprintf("모르는 비트 0x%04x", remaining))
	}
	return fmt.Sprintf("0x%04x(%s)", flags, strings.Join(names, "|"))
}
