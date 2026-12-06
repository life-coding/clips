// log-schema.json의 모듈을 편집할 수 있는 템플릿(tmpl.Template)으로 펼친다 (B3).
//
// 판정은 classify(plan.go)를 그대로 쓴다. 역할마다 원본 gen의 기본 분포와 같은 생성기를
// 고른다 — 그래야 웹 화면에서 내장 템플릿을 열었을 때 "지금 loggen이 만드는 것"이 보이고,
// 거기서 복제해 고칠 수 있다. 장비 이름으로 분기하지 않는다 (ADR-0009).
package gen

import (
	"fmt"
	"strconv"
	"strings"

	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

// 내장 템플릿의 무리 이름. 같은 이벤트 안에서 주소·국가, 장비 ID·이름이 서로 맞아야 한다.
const (
	groupSrc    = "src"
	groupDst    = "dst"
	groupDevice = "device"
)

// BuiltinTemplate은 모듈 하나를 내장 템플릿으로 만든다. moduleID가 nil이 아니면 그 값을
// module_id로 쓴다(숫자 logId가 없는 모듈의 대장 번호, 예: Aips_Event).
func BuiltinTemplate(m *logschema.Module, moduleID *int64) (*tmpl.Template, error) {
	if len(m.Fields) == 0 {
		return nil, fmt.Errorf("모듈 %s: 필드가 없다", m.Key)
	}
	if m.Format.Delimiter == 0 {
		return nil, fmt.Errorf("모듈 %s: 구분자를 알 수 없다", m.Key)
	}
	opt := DefaultOptions()
	t := &tmpl.Template{
		ID:   tmpl.BuiltinPrefix + m.Key,
		Name: m.Key,
	}
	if types := m.DeviceTypes(); len(types) > 0 {
		t.DeviceType = tmpl.Ptr(types[0])
	}
	switch {
	case moduleID != nil:
		t.ModuleID = moduleID
	case m.HasNumericID:
		t.ModuleID = tmpl.Ptr(int64(m.NumericID))
	}
	delim := string(m.Format.Delimiter)
	if m.Format.Delimiter == '\t' {
		delim = `\t`
	}
	prefix := devicePrefix(m)

	if m.Format.Kind == logschema.FormatLEEF2 {
		t.Format = tmpl.LineFormat{Kind: tmpl.FormatLEEF, Delimiter: delim, LEEF: leefFromSchema(m)}
	} else {
		t.Format = tmpl.LineFormat{Kind: tmpl.FormatCSV, Delimiter: delim}
	}

	deviceNameField := ""
	used := map[string]int{}
	for _, f := range m.Fields {
		if m.Format.Kind == logschema.FormatLEEF2 && f.Section == "header" {
			continue
		}
		g := builtinGenerator(m, f, opt, prefix)
		name := uniqueFieldName(f.Name, used)
		if classify(newField(f)) == roleDeviceName && deviceNameField == "" {
			deviceNameField = name
		}
		t.Fields = append(t.Fields, tmpl.Field{Name: name, Generator: g})
	}

	if m.Format.Syslog5424 {
		h := &tmpl.SyslogHeader{
			Kind:     tmpl.HeaderRFC5424,
			Facility: tmpl.Ptr(defaultSyslogFacility),
			Severity: tmpl.Ptr(defaultSyslogSeverity),
			AppName:  strings.ToLower(prefix),
			MsgID:    m.LogID,
		}
		if deviceNameField != "" {
			h.HostnameField = tmpl.Ptr(deviceNameField)
		} else {
			h.Hostname = prefix + "-01"
		}
		t.Header = h
	}
	return t, nil
}

// uniqueFieldName은 템플릿 필드 이름 규칙(영숫자와 _ . @ -, 64자, 겹치지 않음)에 맞춘다.
// 원천에는 header·data 구역에 같은 이름(module, version)이 있거나 공백·괄호가 든 이름이 있다.
// CSV는 이름을 출력하지 않으므로 줄은 그대로다.
func uniqueFieldName(raw string, used map[string]int) string {
	b := []byte(raw)
	for i, c := range b {
		if !fieldNameByte(c) {
			b[i] = '_'
		}
	}
	name := string(b)
	if name == "" {
		name = "field"
	}
	if len(name) > tmpl.MaxFieldName-4 {
		name = name[:tmpl.MaxFieldName-4]
	}
	used[name]++
	if n := used[name]; n > 1 {
		name = name + "_" + strconv.Itoa(n)
		used[name]++
	}
	return name
}

// leefFromSchema는 header 구역 example에서 LEEF 머리 값을 읽는다.
func leefFromSchema(m *logschema.Module) *tmpl.LEEFHeader {
	h := &tmpl.LEEFHeader{Version: "2.0"}
	for _, f := range m.Fields {
		if f.Section != "header" {
			continue
		}
		switch strings.ToLower(f.Name) {
		case "vendor":
			h.Vendor = f.Example
		case "product":
			h.Product = f.Example
		case "version":
			h.ProductVersion = f.Example
		case "eventid":
			h.EventID = f.Example
		case "leefversion":
			if strings.HasSuffix(f.Example, "1.0") {
				h.Version = "1.0"
			}
		}
	}
	return h
}

func weightedToTmpl(items []WeightedValue) []tmpl.Weighted {
	out := make([]tmpl.Weighted, len(items))
	for i, it := range items {
		out[i] = tmpl.Weighted{Value: it.Value, Weight: it.Weight}
	}
	return out
}

func ipGen(opt Options, group string) tmpl.Generator {
	g := &tmpl.GenIP{Cardinality: tmpl.Ptr(opt.IPCardinality), Distribution: tmpl.DistZipf, ZipfS: opt.ZipfS}
	if group != "" {
		g.Group = tmpl.Ptr(group)
	}
	return tmpl.Generator{Kind: tmpl.KindIP, IP: g}
}

func enumGen(items []WeightedValue, group string) tmpl.Generator {
	g := &tmpl.GenEnum{Values: weightedToTmpl(items)}
	if group != "" {
		g.Group = tmpl.Ptr(group)
	}
	return tmpl.Generator{Kind: tmpl.KindEnum, Enum: g}
}

func tsGen(layout, pattern string) tmpl.Generator {
	return tmpl.Generator{Kind: tmpl.KindTimestamp, Timestamp: &tmpl.GenTimestamp{Source: "event", Layout: layout, Pattern: pattern}}
}

func intGen(max int64) tmpl.Generator {
	return tmpl.Generator{Kind: tmpl.KindIntRange, IntRange: &tmpl.GenIntRange{Min: 0, Max: max}}
}

// builtinGenerator는 역할마다 원본 gen의 기본 분포와 같은 생성기를 고른다.
func builtinGenerator(m *logschema.Module, f logschema.Field, opt Options, prefix string) tmpl.Generator {
	fl := newField(f)
	literal := string(sanitizeValue(f.Example, m.Format.Delimiter))
	switch classify(fl) {
	case roleModuleID:
		return tmpl.Fixed(string(sanitizeValue(m.LogID, m.Format.Delimiter)))
	case roleEpochSeconds:
		return tsGen("epoch_s", "")
	case roleDateYMD:
		return tsGen("custom", "yyyyMMdd")
	case roleTimeHMS:
		return tsGen("custom", "HH:mm:ss")
	case roleCompactDateTime:
		return tsGen("custom", "yyyyMMddTHHmmss.SSS")
	case roleSrcIP:
		return ipGen(opt, groupSrc)
	case roleDstIP:
		return ipGen(opt, groupDst)
	case roleAltSrcIP, roleAltDstIP:
		// 같은 설정이라 같은 풀이지만 무리가 없어 출발지와 다른 색인이 나온다(NAT 주소).
		return ipGen(opt, "")
	case roleSrcCountry:
		return enumGen(opt.Countries, groupSrc)
	case roleDstCountry:
		return enumGen(opt.Countries, groupDst)
	case roleAnyCountry:
		return enumGen(opt.Countries, "")
	case rolePort:
		ports := make([]tmpl.PortWeight, 0, len(opt.Ports))
		for _, p := range opt.Ports {
			n, err := strconv.Atoi(p.Value)
			if err != nil {
				continue
			}
			ports = append(ports, tmpl.PortWeight{Port: n, Weight: p.Weight})
		}
		return tmpl.Generator{Kind: tmpl.KindPort, Port: &tmpl.GenPort{
			Values: ports, RandomRatio: opt.PortRandomRatio,
			RandomMin: tmpl.Ptr(firstEphemeralPort), RandomMax: tmpl.Ptr(65535),
		}}
	case roleProto:
		if fl.NumericExample {
			return enumGen(DefaultProtoNumbers, "")
		}
		return enumGen(DefaultProtoNames, "")
	case roleUserName:
		return tmpl.Generator{Kind: tmpl.KindPattern, Pattern: &tmpl.GenPattern{
			Pattern: "user####", Cardinality: tmpl.Ptr(opt.UserCardinality), Distribution: tmpl.DistZipf, ZipfS: opt.ZipfS,
		}}
	case roleDomain:
		return tmpl.Generator{Kind: tmpl.KindPattern, Pattern: &tmpl.GenPattern{
			Pattern: "host####" + exampleDomain, Cardinality: tmpl.Ptr(opt.DomainCardinality), Distribution: tmpl.DistZipf, ZipfS: opt.ZipfS,
		}}
	case roleURIPath:
		// 원본은 접두어 4개 × 숫자 1만이다. 같은 모양의 목록을 만들어 둔다("login"이 섞여야
		// 부분 일치 질의 Q4가 의미 있다).
		vals := make([]tmpl.Weighted, 0, len(uriPrefixes)*10)
		for _, p := range uriPrefixes {
			for i := 1; i <= 10; i++ {
				vals = append(vals, tmpl.Weighted{Value: p + strconv.Itoa(i*731%uriPathSpace), Weight: 1})
			}
		}
		return tmpl.Generator{Kind: tmpl.KindEnum, Enum: &tmpl.GenEnum{Values: vals}}
	case roleNumericID, roleCounterInt:
		return intGen(int64(valueRange(fl.Example)) - 1)
	case roleSession:
		return intGen(int64(opt.SessionCardinality) - 1)
	case roleCounterFloat:
		return tmpl.Generator{Kind: tmpl.KindFloatRange, FloatRange: &tmpl.GenFloatRange{
			Min: 0, Max: float64(valueRange(fl.Example)), Decimals: tmpl.Ptr(2),
		}}
	case roleDeviceID:
		return tmpl.Generator{Kind: tmpl.KindCharset, Charset: &tmpl.GenCharset{
			Charset: "hex", MinLength: 6, MaxLength: 6, Cardinality: tmpl.Ptr(opt.DeviceCardinality), Group: tmpl.Ptr(groupDevice),
		}}
	case roleDeviceName:
		names := make([]WeightedValue, opt.DeviceCardinality)
		for i := range names {
			names[i] = WeightedValue{Value: fmt.Sprintf("%s-%02d", prefix, i+1), Weight: 1}
		}
		return enumGen(names, groupDevice)
	case roleAction:
		return tmpl.Fixed(literal)
	}
	return tmpl.Fixed(literal)
}

// fieldNameByte는 이름에 쓸 수 있는 글자인지 본다(정규식 대신 바이트 비교).
func fieldNameByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '@' || c == '-'
}
