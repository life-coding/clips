// 스키마 사전(schema/dictionaries)에서 생성기가 쓸 값 목록을 읽는다.
//
// dictionary 생성기는 **장비가 보내는 원본 값**을 내야 수신 측 파서가 해석한다. 그래서
// 사전 파일의 변환표(tables: 장비 코드 → 공통 라벨)의 **키**가 코드다. severity의 scale처럼
// 공통 모델의 코드(장비 원본이 아님)는 Note로 알린다.
package tmpl

import (
	"encoding/json"
	"fmt"
	"io/fs"
	"path"
	"sort"
	"strconv"
	"strings"
)

// DictEntry는 코드 하나와 라벨이다.
type DictEntry struct {
	Code  string `json:"code"`
	Label string `json:"label,omitempty"`
}

// Dictionary는 이름 붙은 값 목록이다 (spec Catalog.dictionaries).
type Dictionary struct {
	Name   string      `json:"name"`
	Note   string      `json:"note,omitempty"`
	Values []DictEntry `json:"values"`
}

// DeviceType은 장비 유형 하나다 (spec Catalog.device_types).
type DeviceType struct {
	Code int    `json:"code"`
	Name string `json:"name"`
}

// Dictionaries는 읽은 사전 전부다. 만든 뒤에는 읽기 전용이라 여러 goroutine이 함께 읽어도 된다.
type Dictionaries struct {
	list   []Dictionary
	byName map[string]*Dictionary
	types  []DeviceType
}

// 사전 파일 상한. 저장소의 파일은 수 KB지만 --schema로 다른 경로를 줄 수 있어 신뢰하지 않는다.
const (
	maxDictFileBytes = 4 << 20
	maxDictEntries   = MaxEnumValues
)

// 사전 목록에 넣지 않는 파일. 화면 표시용 목록·대장·OCSF 변환이라 장비 원본 값이 아니다.
var skipDictFiles = map[string]bool{
	"display.json": true, "module-id.json": true, "device-type.json": true, "action-ocsf.json": true,
}

// LoadDictionaries는 dir 안의 사전 파일을 읽는다. dir이 없으면 빈 사전을 돌려준다
// (사전 없이도 다른 생성기는 쓸 수 있다). fsys는 실제 디렉터리(os.DirFS) 또는 내장 파일이다.
func LoadDictionaries(fsys fs.FS, dir string) (*Dictionaries, error) {
	d := &Dictionaries{byName: map[string]*Dictionary{}}
	entries, err := fs.ReadDir(fsys, dir)
	if err != nil {
		return d, nil //nolint:nilerr // 사전 디렉터리가 없으면 사전 생성기만 못 쓴다. 위 주석 참고
	}
	for _, e := range entries {
		name := e.Name()
		if e.IsDir() || !strings.HasSuffix(name, ".json") {
			continue
		}
		raw, err := readLimited(fsys, path.Join(dir, name))
		if err != nil {
			return nil, err
		}
		if name == "device-type.json" {
			if err := d.readDeviceTypes(raw); err != nil {
				return nil, fmt.Errorf("사전 %s: %w", name, err)
			}
			continue
		}
		if skipDictFiles[name] {
			continue
		}
		if err := d.readTables(strings.TrimSuffix(name, ".json"), raw); err != nil {
			return nil, fmt.Errorf("사전 %s: %w", name, err)
		}
	}
	sort.Slice(d.list, func(i, j int) bool { return d.list[i].Name < d.list[j].Name })
	for i := range d.list {
		d.byName[d.list[i].Name] = &d.list[i]
	}
	return d, nil
}

func readLimited(fsys fs.FS, p string) ([]byte, error) {
	st, err := fs.Stat(fsys, p)
	if err != nil {
		return nil, fmt.Errorf("사전 %s: %w", p, err)
	}
	if st.Size() > maxDictFileBytes {
		return nil, fmt.Errorf("사전 %s: %d바이트로 상한 %d를 넘는다", p, st.Size(), maxDictFileBytes)
	}
	return fs.ReadFile(fsys, p)
}

func (d *Dictionaries) readDeviceTypes(raw []byte) error {
	var doc struct {
		DeviceTypes []struct {
			Code int    `json:"code"`
			Name string `json:"name"`
		} `json:"device_types"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		return err
	}
	for _, t := range doc.DeviceTypes {
		d.types = append(d.types, DeviceType{Code: t.Code, Name: t.Name})
	}
	sort.Slice(d.types, func(i, j int) bool { return d.types[i].Code < d.types[j].Code })
	return nil
}

// readTables는 tables(장비 코드 → 라벨)와 scale(공통 코드 → 라벨)을 읽는다.
func (d *Dictionaries) readTables(stem string, raw []byte) error {
	var doc struct {
		Tables map[string]struct {
			Values map[string]any `json:"values"`
		} `json:"tables"`
		Scale map[string]any `json:"scale"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		return err
	}
	for tname, t := range doc.Tables {
		if len(t.Values) == 0 {
			continue
		}
		d.list = append(d.list, Dictionary{Name: stem + "." + tname, Values: entriesOf(t.Values)})
	}
	if len(doc.Scale) > 0 {
		d.list = append(d.list, Dictionary{
			Name:   stem,
			Note:   "공통 모델의 코드값이다(장비 원본 값이 아니다). 장비 원본을 흉내 내려면 " + stem + ".<표> 사전을 쓴다",
			Values: entriesOf(doc.Scale),
		})
	}
	return nil
}

// entriesOf는 코드 → 라벨 맵을 코드 순서로 편다. 숫자 코드는 숫자 순서로.
func entriesOf(m map[string]any) []DictEntry {
	out := make([]DictEntry, 0, len(m))
	for k, v := range m {
		if len(out) >= maxDictEntries {
			break
		}
		label := ""
		switch x := v.(type) {
		case string:
			label = x
		case float64:
			label = strconv.FormatFloat(x, 'f', -1, 64)
		default:
			if b, err := json.Marshal(x); err == nil {
				label = string(b)
			}
		}
		out = append(out, DictEntry{Code: k, Label: label})
	}
	sort.Slice(out, func(i, j int) bool {
		a, errA := strconv.ParseInt(out[i].Code, 10, 64)
		b, errB := strconv.ParseInt(out[j].Code, 10, 64)
		if errA == nil && errB == nil {
			return a < b
		}
		return out[i].Code < out[j].Code
	})
	return out
}

// List는 사전 전부를 이름 순서로 돌려준다. 호출자는 고치지 않는다.
func (d *Dictionaries) List() []Dictionary {
	if d == nil {
		return nil
	}
	return d.list
}

// Get은 이름으로 사전을 찾는다.
func (d *Dictionaries) Get(name string) (*Dictionary, bool) {
	if d == nil {
		return nil, false
	}
	v, ok := d.byName[name]
	return v, ok
}

// DeviceTypes는 장비 유형 목록이다(A8 이후 한 단계 목록, 폐기 코드는 원천에 없으므로 빠진다).
func (d *Dictionaries) DeviceTypes() []DeviceType {
	if d == nil {
		return nil
	}
	return d.types
}
