// record.proto와 Go 쪽 필드 번호의 대조 (작업 C2).
//
// # 왜 필요한가
//
// Go writer는 생성 코드(gen/journalv1alpha1/record.pb.go)로 쓰는데, 그 파일은 커밋된
// 결과물이다. spec/journal/record.proto가 바뀌어도 누가 `buf generate`를 다시 돌리기 전까지는
// 그대로다. 그러면 Go와 Java가 둘 다 낡은 번호로 "서로 일치"하면서 계약과 어긋난다.
// reader.go에는 생성 코드조차 거치지 않는 손으로 쓴 번호(eventTimeFieldNumber)도 있다.
//
// # 무엇을 골랐는가: buf 재생성 비교 대신 기술자 대조
//
// CI의 go 잡에는 buf·protoc가 없다(.github/workflows/ci.yml). 그래서 "다시 만들어 바이트
// 비교"는 CI에서 돌 수 없다. 대신 record.proto를 이 파일의 최소 파서로 읽고, 생성 코드에
// 들어 있는 기술자(protoreflect)와 **메시지·필드 이름, 번호, 타입, repeated·packed, oneof,
// 열거 값**을 양방향으로 대조한다. 와이어 포맷을 정하는 것은 이것뿐이므로 주석·옵션 차이는
// 보지 않는다.
package journal

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"testing"
	"unicode"

	"google.golang.org/protobuf/reflect/protoreflect"

	"github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// recordProtoPath는 계약 원본이다. 이 테스트는 journal/go에서 돈다.
func recordProtoPath() string {
	return filepath.Join("..", "..", "spec", "journal", "record.proto")
}

type protoField struct {
	name     string
	number   int
	typ      string // proto에 적힌 그대로
	repeated bool
	oneof    string
}

type protoFile struct {
	pkg      string
	messages map[string][]protoField
	enums    map[string]map[string]int
}

func TestHandWrittenFieldNumbersMatchDescriptor(t *testing.T) {
	desc := (&journalv1alpha1.JournalRecord{}).ProtoReflect().Descriptor()
	f := desc.Fields().ByName("event_time_us")
	if f == nil {
		t.Fatal("JournalRecord.event_time_us가 생성 기술자에 없다")
	}
	if f.Number() != eventTimeFieldNumber {
		t.Errorf("eventTimeFieldNumber = %d, 생성 기술자는 %d", eventTimeFieldNumber, f.Number())
	}
	// peekEventTimeUS는 varint로만 읽고 int64(value)로 해석한다. sint64(zigzag)나 fixed64로
	// 바뀌면 번호가 같아도 값이 틀린다.
	if f.Kind() != protoreflect.Int64Kind || f.Cardinality() == protoreflect.Repeated {
		t.Errorf("event_time_us의 타입이 %v %v다. peekEventTimeUS는 단일 int64(varint)를 가정한다",
			f.Cardinality(), f.Kind())
	}
}

func TestGeneratedCodeMatchesRecordProto(t *testing.T) {
	src, err := os.ReadFile(recordProtoPath())
	if err != nil {
		t.Fatal(err)
	}
	want, err := parseProto(string(src))
	if err != nil {
		t.Fatal(err)
	}
	fd := journalv1alpha1.File_record_proto

	var problems []string
	add := func(format string, args ...any) { problems = append(problems, fmt.Sprintf(format, args...)) }

	if string(fd.Package()) != want.pkg {
		add("package: proto %q, 생성 코드 %q", want.pkg, fd.Package())
	}

	// 메시지와 필드: proto → 생성 코드
	for name, fields := range want.messages {
		md := fd.Messages().ByName(protoreflect.Name(name))
		if md == nil {
			add("message %s: proto에 있는데 생성 코드에 없다", name)
			continue
		}
		for _, pf := range fields {
			gf := md.Fields().ByName(protoreflect.Name(pf.name))
			if gf == nil {
				add("%s.%s: proto에 있는데 생성 코드에 없다", name, pf.name)
				continue
			}
			for _, p := range compareField(want, pf, gf) {
				add("%s.%s: %s", name, pf.name, p)
			}
		}
		// 생성 코드 → proto
		for i := 0; i < md.Fields().Len(); i++ {
			gf := md.Fields().Get(i)
			if !hasField(fields, string(gf.Name())) {
				add("%s.%s = %d: 생성 코드에 있는데 proto에 없다", name, gf.Name(), gf.Number())
			}
		}
	}
	for i := 0; i < fd.Messages().Len(); i++ {
		md := fd.Messages().Get(i)
		if _, ok := want.messages[string(md.Name())]; !ok {
			add("message %s: 생성 코드에 있는데 proto에 없다", md.Name())
		}
		if md.Messages().Len() > 0 || md.Enums().Len() > 0 {
			add("message %s: 생성 코드에 중첩 선언이 있다(이 대조가 보지 않는 구조)", md.Name())
		}
	}

	// 열거 값. JournalRecord.flags의 비트 의미가 여기서 온다.
	for name, values := range want.enums {
		ed := fd.Enums().ByName(protoreflect.Name(name))
		if ed == nil {
			add("enum %s: proto에 있는데 생성 코드에 없다", name)
			continue
		}
		for vname, num := range values {
			ev := ed.Values().ByName(protoreflect.Name(vname))
			if ev == nil {
				add("%s.%s: proto에 있는데 생성 코드에 없다", name, vname)
			} else if int(ev.Number()) != num {
				add("%s.%s: proto %d, 생성 코드 %d", name, vname, num, ev.Number())
			}
		}
		if ed.Values().Len() != len(values) {
			add("enum %s: 값 개수가 proto %d, 생성 코드 %d", name, len(values), ed.Values().Len())
		}
	}
	if fd.Enums().Len() != len(want.enums) {
		add("enum 개수가 proto %d, 생성 코드 %d", len(want.enums), fd.Enums().Len())
	}

	if len(problems) > 0 {
		sort.Strings(problems)
		t.Fatalf("gen/journalv1alpha1/record.pb.go가 spec/journal/record.proto와 어긋난다. "+
			"buf generate로 다시 만든다(journal/go/buf.gen.yaml):\n  %s", strings.Join(problems, "\n  "))
	}
}

func hasField(fields []protoField, name string) bool {
	for _, f := range fields {
		if f.name == name {
			return true
		}
	}
	return false
}

// scalarKinds는 proto 스칼라 타입 이름 → protoreflect 종류다. 와이어 타입은 종류가 정한다.
var scalarKinds = map[string]protoreflect.Kind{
	"double": protoreflect.DoubleKind, "float": protoreflect.FloatKind,
	"int32": protoreflect.Int32Kind, "int64": protoreflect.Int64Kind,
	"uint32": protoreflect.Uint32Kind, "uint64": protoreflect.Uint64Kind,
	"sint32": protoreflect.Sint32Kind, "sint64": protoreflect.Sint64Kind,
	"fixed32": protoreflect.Fixed32Kind, "fixed64": protoreflect.Fixed64Kind,
	"sfixed32": protoreflect.Sfixed32Kind, "sfixed64": protoreflect.Sfixed64Kind,
	"bool": protoreflect.BoolKind, "string": protoreflect.StringKind, "bytes": protoreflect.BytesKind,
}

func compareField(file protoFile, pf protoField, gf protoreflect.FieldDescriptor) []string {
	var out []string
	if int(gf.Number()) != pf.number {
		out = append(out, fmt.Sprintf("번호: proto %d, 생성 코드 %d", pf.number, gf.Number()))
	}
	if kind, ok := scalarKinds[pf.typ]; ok {
		if gf.Kind() != kind {
			out = append(out, fmt.Sprintf("타입: proto %s, 생성 코드 %v", pf.typ, gf.Kind()))
		}
	} else if _, ok := file.messages[pf.typ]; ok {
		if gf.Kind() != protoreflect.MessageKind || string(gf.Message().Name()) != pf.typ {
			out = append(out, fmt.Sprintf("타입: proto message %s, 생성 코드 %v", pf.typ, gf.Kind()))
		}
	} else if _, ok := file.enums[pf.typ]; ok {
		if gf.Kind() != protoreflect.EnumKind || string(gf.Enum().Name()) != pf.typ {
			out = append(out, fmt.Sprintf("타입: proto enum %s, 생성 코드 %v", pf.typ, gf.Kind()))
		}
	} else {
		out = append(out, "proto의 타입 "+pf.typ+"을 이 파서가 모른다")
	}
	if (gf.Cardinality() == protoreflect.Repeated) != pf.repeated {
		out = append(out, fmt.Sprintf("repeated: proto %v, 생성 코드 %v", pf.repeated, gf.Cardinality()))
	}
	// proto3의 repeated 숫자 스칼라는 packed가 기본이다. 필드 옵션은 파서가 받지 않으므로
	// proto 쪽은 언제나 기본값이다. packed 여부는 와이어 타입을 바꾼다.
	_, scalar := scalarKinds[pf.typ]
	wantPacked := pf.repeated && scalar && pf.typ != "string" && pf.typ != "bytes"
	if gf.IsPacked() != wantPacked {
		out = append(out, fmt.Sprintf("packed: proto %v, 생성 코드 %v", wantPacked, gf.IsPacked()))
	}
	gotOneof := ""
	if o := gf.ContainingOneof(); o != nil && !o.IsSynthetic() {
		gotOneof = string(o.Name())
	}
	if gotOneof != pf.oneof {
		out = append(out, fmt.Sprintf("oneof: proto %q, 생성 코드 %q", pf.oneof, gotOneof))
	}
	return out
}

// --- 최소 proto 파서 -------------------------------------------------------
//
// 새 의존성 없이 record.proto를 읽기 위한 것이다(C2). syntax, package, option, enum,
// message 안의 스칼라·메시지·repeated·oneof 필드만 받는다. **모르는 구문은 오류다** —
// 조용히 넘기면 그 선언을 못 본 채 대조가 통과한다. 필드 옵션([packed = false] 등)은
// 와이어 타입을 바꿀 수 있으므로 받지 않는다. Java 쪽 MinimalProtoParser와 같은 범위다.

type protoParser struct {
	toks []string
	pos  int
}

func parseProto(src string) (pf protoFile, err error) {
	toks, err := tokenizeProto(src)
	if err != nil {
		return protoFile{}, err
	}
	p := &protoParser{toks: toks}
	defer func() {
		if r := recover(); r != nil {
			perr, ok := r.(protoParseError)
			if !ok {
				panic(r)
			}
			err = perr
		}
	}()
	return p.file(), nil
}

type protoParseError string

func (e protoParseError) Error() string { return string(e) }

func (p *protoParser) fail(format string, args ...any) {
	panic(protoParseError(fmt.Sprintf("record.proto 파싱 실패 (토큰 %d): ", p.pos) + fmt.Sprintf(format, args...)))
}

func (p *protoParser) peek() string {
	if p.pos >= len(p.toks) {
		p.fail("파일이 예상보다 일찍 끝났다")
	}
	return p.toks[p.pos]
}

func (p *protoParser) next() string {
	t := p.peek()
	p.pos++
	return t
}

func (p *protoParser) expect(want string) {
	if got := p.next(); got != want {
		p.fail("%q를 기대했는데 %q", want, got)
	}
}

func (p *protoParser) ident() string {
	t := p.next()
	r := rune(t[0])
	if !unicode.IsLetter(r) && r != '_' {
		p.fail("식별자를 기대했는데 %q", t)
	}
	return t
}

func (p *protoParser) number() int {
	t := p.next()
	n, err := strconv.Atoi(t)
	if err != nil {
		p.fail("10진 정수를 기대했는데 %q", t)
	}
	return n
}

func (p *protoParser) file() protoFile {
	out := protoFile{messages: map[string][]protoField{}, enums: map[string]map[string]int{}}
	for p.pos < len(p.toks) {
		switch kw := p.next(); kw {
		case "syntax":
			p.expect("=")
			if v := p.next(); v != `"proto3"` {
				p.fail("proto3만 지원한다: %s", v)
			}
			p.expect(";")
		case "package":
			out.pkg = p.ident()
			p.expect(";")
		case "option":
			p.ident()
			p.expect("=")
			p.next()
			p.expect(";")
		case "enum":
			name := p.ident()
			if _, dup := out.enums[name]; dup {
				p.fail("이름 중복: %s", name)
			}
			out.enums[name] = p.enumBody()
		case "message":
			name := p.ident()
			if _, dup := out.messages[name]; dup {
				p.fail("이름 중복: %s", name)
			}
			out.messages[name] = p.messageBody(name)
		default:
			p.fail("지원하지 않는 최상위 구문: %s", kw)
		}
	}
	return out
}

func (p *protoParser) enumBody() map[string]int {
	values := map[string]int{}
	p.expect("{")
	for p.peek() != "}" {
		name := p.ident()
		p.expect("=")
		n := p.number()
		if p.peek() == "[" {
			p.fail("열거 값 옵션은 지원하지 않는다: %s", name)
		}
		p.expect(";")
		if _, dup := values[name]; dup {
			p.fail("열거 값 이름 중복: %s", name)
		}
		values[name] = n
	}
	p.expect("}")
	return values
}

func (p *protoParser) messageBody(message string) []protoField {
	var fields []protoField
	names := map[string]bool{}
	numbers := map[int]bool{}
	addField := func(f protoField) {
		if names[f.name] || numbers[f.number] {
			p.fail("%s: 필드 이름 또는 번호 중복: %s = %d", message, f.name, f.number)
		}
		names[f.name], numbers[f.number] = true, true
		fields = append(fields, f)
	}
	p.expect("{")
	for p.peek() != "}" {
		first := p.ident()
		switch first {
		case "oneof":
			oneof := p.ident()
			p.expect("{")
			for p.peek() != "}" {
				typ := p.ident()
				if typ == "repeated" || typ == "optional" {
					p.fail("oneof 안의 레이블: %s", typ)
				}
				addField(p.fieldRest(typ, false, oneof))
			}
			p.expect("}")
		case "repeated":
			addField(p.fieldRest(p.ident(), true, ""))
		case "message", "enum", "map", "reserved", "extensions", "extend", "option", "optional", "group":
			// optional은 proto3에서 필드 존재(presence)를 바꾼다. 지금 계약에 없으므로 보이면
			// 사람이 이 파서와 두 reader를 함께 본다.
			p.fail("지원하지 않는 메시지 안 구문: %s", first)
		default:
			addField(p.fieldRest(first, false, ""))
		}
	}
	p.expect("}")
	return fields
}

func (p *protoParser) fieldRest(typ string, repeated bool, oneof string) protoField {
	if strings.Contains(typ, ".") {
		p.fail("한정된 타입 이름은 지원하지 않는다: %s", typ)
	}
	name := p.ident()
	p.expect("=")
	n := p.number()
	if n < 1 || n > 536870911 || (n >= 19000 && n <= 19999) {
		p.fail("올바르지 않은 필드 번호: %s = %d", name, n)
	}
	if p.peek() == "[" {
		p.fail("필드 옵션은 지원하지 않는다(와이어 타입을 바꿀 수 있다): %s", name)
	}
	p.expect(";")
	return protoField{name: name, number: n, typ: typ, repeated: repeated, oneof: oneof}
}

// tokenizeProto는 주석과 공백을 버리고 식별자, 10진 정수, 문자열, 한 글자 기호로 나눈다.
func tokenizeProto(s string) ([]string, error) {
	var out []string
	isIdentPart := func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) || r == '_' || r == '.' }
	rs := []rune(s)
	for i := 0; i < len(rs); {
		r := rs[i]
		switch {
		case unicode.IsSpace(r):
			i++
		case r == '/' && i+1 < len(rs) && rs[i+1] == '/':
			for i < len(rs) && rs[i] != '\n' {
				i++
			}
		case r == '/' && i+1 < len(rs) && rs[i+1] == '*':
			j := i + 2
			for j+1 < len(rs) && (rs[j] != '*' || rs[j+1] != '/') {
				j++
			}
			if j+1 >= len(rs) {
				return nil, fmt.Errorf("닫히지 않은 블록 주석")
			}
			i = j + 2
		case r == '"':
			j := i + 1
			for j < len(rs) && rs[j] != '"' {
				j++
			}
			if j >= len(rs) {
				return nil, fmt.Errorf("닫히지 않은 문자열")
			}
			out = append(out, string(rs[i:j+1]))
			i = j + 1
		case unicode.IsLetter(r) || r == '_':
			j := i
			for j < len(rs) && isIdentPart(rs[j]) {
				j++
			}
			out = append(out, string(rs[i:j]))
			i = j
		case unicode.IsDigit(r) || r == '-':
			j := i + 1
			for j < len(rs) && (unicode.IsLetter(rs[j]) || unicode.IsDigit(rs[j])) {
				j++
			}
			out = append(out, string(rs[i:j]))
			i = j
		case strings.ContainsRune("{}=;[]<>(),", r):
			out = append(out, string(r))
			i++
		default:
			return nil, fmt.Errorf("모르는 문자 %q (위치 %d)", r, i)
		}
	}
	return out, nil
}

func TestProtoParserRejectsUnsupportedSyntax(t *testing.T) {
	cases := []string{
		`syntax = "proto3"; import "x.proto";`,
		`syntax = "proto3"; message M { map<string, int64> m = 1; }`,
		`syntax = "proto3"; message M { reserved 2; }`,
		`syntax = "proto3"; message M { repeated int64 v = 1 [packed = false]; }`,
		`syntax = "proto3"; message M { message N {} }`,
		`syntax = "proto3"; message M { optional int64 v = 1; }`,
		`syntax = "proto3"; message M { int64 a = 1; int64 b = 1; }`,
		`syntax = "proto2";`,
	}
	for _, src := range cases {
		if _, err := parseProto(src); err == nil {
			t.Errorf("거절해야 한다: %s", src)
		}
	}
}
