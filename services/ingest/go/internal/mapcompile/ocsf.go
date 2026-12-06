// OCSF 고정 버전 스냅샷 + 자체 확장 (ADR-0011 §2·§6). Java OcsfSchema와 같은 규칙이다.

package mapcompile

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
)

// ocsfClass는 OCSF 클래스 하나(코어 또는 자체 확장)다.
type ocsfClass struct {
	uid         int
	categoryUID int
	caption     string
	deprecated  bool
	attributes  map[string]string // 최상위 속성 → 타입(객체 이름, 배열은 [])
	deprAttrs   map[string]bool
	enums       map[string]map[int64]string
}

// enumOf는 클래스의 enum이다. 그 속성이 없으면 nil.
func (c *ocsfClass) enumOf(attr string) map[int64]string { return c.enums[attr] }

type ocsfSchema struct {
	version     string
	classes     map[int]*ocsfClass
	base        *ocsfClass
	objects     map[string]map[string]string
	deprObjAttr map[string]map[string]bool
	deprObjects map[string]bool
	extAttrs    map[string]string
}

// 스냅샷 파일 모양(OcsfSnapshotBuilder가 만든다).
type snapshotJSON struct {
	Version    string `json:"ocsf_version"`
	Categories []struct {
		UID  int    `json:"uid"`
		Name string `json:"name"`
	} `json:"categories"`
	Classes   []classJSON `json:"classes"`
	BaseEvent classJSON   `json:"base_event"`
	Objects   []struct {
		Name       string            `json:"name"`
		Deprecated bool              `json:"deprecated"`
		Attributes map[string]string `json:"attributes"`
		DeprAttrs  []string          `json:"deprecated_attributes"`
	} `json:"objects"`
}

type classJSON struct {
	UID         int                          `json:"uid"`
	Caption     string                       `json:"caption"`
	CategoryUID int                          `json:"category_uid"`
	Deprecated  bool                         `json:"deprecated"`
	Attributes  map[string]string            `json:"attributes"`
	DeprAttrs   []string                     `json:"deprecated_attributes"`
	Enums       map[string]map[string]string `json:"enums"`
}

// 스냅샷은 약 450 KB다. 콘텐츠 팩 파일의 상한은 넉넉히 둔다(신뢰 입력이지만 무한히 읽지 않는다).
const contentFileLimit = 32 << 20

func loadOcsf(ocsfDir, version string) (*ocsfSchema, error) {
	var snap snapshotJSON
	if err := readFile(filepath.Join(ocsfDir, version, "snapshot.json"), &snap, contentFileLimit); err != nil {
		return nil, err
	}
	if snap.Version != version {
		return nil, fmt.Errorf("OCSF 스냅샷 버전 %s가 registry.json의 %s와 다르다", snap.Version, version)
	}
	o := &ocsfSchema{version: version, classes: map[int]*ocsfClass{}, objects: map[string]map[string]string{},
		deprObjAttr: map[string]map[string]bool{}, deprObjects: map[string]bool{}}
	for i := range snap.Classes {
		c, err := classOf(&snap.Classes[i])
		if err != nil {
			return nil, err
		}
		o.classes[c.uid] = c
	}
	base, err := classOf(&snap.BaseEvent)
	if err != nil {
		return nil, err
	}
	o.base = base
	for _, obj := range snap.Objects {
		o.objects[obj.Name] = obj.Attributes
		o.deprObjAttr[obj.Name] = setOf(obj.DeprAttrs)
		if obj.Deprecated {
			o.deprObjects[obj.Name] = true
		}
	}
	categoryByName := map[string]int{}
	for _, c := range snap.Categories {
		categoryByName[c.Name] = c.UID
	}
	if err := o.loadExtension(filepath.Join(ocsfDir, "extension"), categoryByName); err != nil {
		return nil, err
	}
	return o, nil
}

func classOf(c *classJSON) (*ocsfClass, error) {
	out := &ocsfClass{uid: c.UID, categoryUID: c.CategoryUID, caption: c.Caption, deprecated: c.Deprecated,
		attributes: c.Attributes, deprAttrs: setOf(c.DeprAttrs), enums: map[string]map[int64]string{}}
	for attr, values := range c.Enums {
		m, err := int64Keyed(values)
		if err != nil {
			return nil, fmt.Errorf("OCSF 클래스 %d enum %s: %w", c.UID, attr, err)
		}
		out.enums[attr] = m
	}
	return out, nil
}

func int64Keyed(values map[string]string) (map[int64]string, error) {
	out := make(map[int64]string, len(values))
	for k, v := range values {
		n, err := strconv.ParseInt(k, 10, 64)
		if err != nil {
			return nil, fmt.Errorf("정수가 아닌 enum 키 %s", quote(k))
		}
		out[n] = v
	}
	return out, nil
}

func setOf(list []string) map[string]bool {
	out := make(map[string]bool, len(list))
	for _, s := range list {
		out[s] = true
	}
	return out
}

// loadExtension은 자체 확장(schema/ocsf/extension/)을 읽어 클래스 표에 더한다. Java OcsfSchema.Extension.load와 같은
// 검사를 한다: 확장 속성이 코어와 겹치지 않음, 확장 클래스 uid = category_uid * 1000 + uid 모양, 코어와 겹치지 않음.
func (o *ocsfSchema) loadExtension(dir string, categoryByName map[string]int) error {
	var dict struct {
		Attributes map[string]json.RawMessage `json:"attributes"`
	}
	if err := readFile(filepath.Join(dir, "dictionary.json"), &dict, contentFileLimit); err != nil {
		return err
	}
	o.extAttrs = map[string]string{}
	for _, name := range dataKeys(dict.Attributes) {
		var a struct {
			Type string `json:"type"`
		}
		if err := json.Unmarshal(dict.Attributes[name], &a); err != nil || a.Type == "" {
			return fmt.Errorf("확장 사전 속성 %s에 type이 없다", name)
		}
		if _, core := o.base.attributes[name]; core {
			return fmt.Errorf("확장 속성 %s가 OCSF 코어에 이미 있다", name)
		}
		for _, c := range o.classes {
			if _, core := c.attributes[name]; core {
				return fmt.Errorf("확장 속성 %s가 OCSF 코어에 이미 있다", name)
			}
		}
		o.extAttrs[name] = a.Type
	}
	entries, err := os.ReadDir(filepath.Join(dir, "events"))
	if err != nil {
		return fmt.Errorf("확장 클래스 디렉터리 읽기 실패: %w", err)
	}
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		if err := o.loadExtensionClass(filepath.Join(dir, "events", e.Name()), categoryByName); err != nil {
			return err
		}
	}
	return nil
}

func (o *ocsfSchema) loadExtensionClass(path string, categoryByName map[string]int) error {
	var c struct {
		Caption    string                     `json:"caption"`
		Category   string                     `json:"category"`
		ClassUID   int                        `json:"internal_class_uid"`
		Extends    string                     `json:"extends"`
		Attributes map[string]json.RawMessage `json:"attributes"`
	}
	if err := readFile(path, &c, contentFileLimit); err != nil {
		return err
	}
	if c.Extends != "base_event" {
		return fmt.Errorf("%s: 확장 클래스는 base_event만 상속한다", path)
	}
	categoryUID, ok := categoryByName[c.Category]
	if !ok {
		return fmt.Errorf("%s: OCSF 스냅샷에 없는 카테고리 %s", path, quote(c.Category))
	}
	if c.ClassUID/1000 != categoryUID {
		return fmt.Errorf("%s: internal_class_uid %d는 category_uid * 1000 + uid 모양이어야 한다", path, c.ClassUID)
	}
	if _, core := o.classes[c.ClassUID]; core {
		return fmt.Errorf("%s: internal_class_uid %d가 OCSF 코어 클래스와 겹친다", path, c.ClassUID)
	}
	cls := &ocsfClass{uid: c.ClassUID, categoryUID: categoryUID, caption: c.Caption, attributes: map[string]string{},
		deprAttrs: map[string]bool{}, enums: map[string]map[int64]string{}}
	for k, v := range o.base.attributes {
		cls.attributes[k] = v
	}
	for k, v := range o.base.enums {
		cls.enums[k] = v
	}
	for _, attr := range dataKeys(c.Attributes) {
		typ, ok := o.base.attributes[attr]
		if !ok {
			typ, ok = o.extAttrs[attr]
		}
		if !ok {
			return fmt.Errorf("%s: 속성 %s가 base_event에도 확장 사전에도 없다", path, attr)
		}
		cls.attributes[attr] = typ
		var a struct {
			Enum map[string]struct {
				Caption string `json:"caption"`
			} `json:"enum"`
		}
		if err := json.Unmarshal(c.Attributes[attr], &a); err != nil {
			return fmt.Errorf("%s: 속성 %s: %w", path, attr, err)
		}
		if a.Enum == nil {
			continue
		}
		merged := map[int64]string{}
		for k, v := range cls.enums[attr] {
			merged[k] = v
		}
		for k, v := range a.Enum {
			n, err := strconv.ParseInt(k, 10, 64)
			if err != nil {
				return fmt.Errorf("%s: 정수가 아닌 enum 키 %s", path, quote(k))
			}
			merged[n] = v.Caption
		}
		cls.enums[attr] = merged
	}
	o.classes[c.ClassUID] = cls
	return nil
}

// usableClass는 매핑이 쓸 클래스를 찾는다. 스냅샷·확장에 없거나 폐기된 클래스면 이유를 돌려준다
// (Java OcsfSchema.requireUsableClass).
func (o *ocsfSchema) usableClass(uid int) (*ocsfClass, string) {
	c, ok := o.classes[uid]
	if !ok {
		return nil, fmt.Sprintf("class_uid %d가 OCSF %s 스냅샷에도 자체 확장에도 없다", uid, o.version)
	}
	if c.deprecated {
		return nil, fmt.Sprintf("class_uid %d (%s)는 OCSF %s에서 폐기된 클래스다. 대체 클래스를 쓴다", uid, c.caption, o.version)
	}
	return c, ""
}

// allUsable은 공통 필드 경로 검사 범위다: base_event + 폐기되지 않은 모든 클래스.
func (o *ocsfSchema) allUsable() []*ocsfClass {
	out := []*ocsfClass{o.base}
	uids := make([]int, 0, len(o.classes))
	for uid := range o.classes {
		uids = append(uids, uid)
	}
	sort.Ints(uids)
	for _, uid := range uids {
		if c := o.classes[uid]; !c.deprecated {
			out = append(out, c)
		}
	}
	return out
}

// checkPath는 ocsf_path가 스냅샷(또는 자체 확장)에 있는지 본다. Java OcsfSchema.checkPath와 같은 규칙이다:
// 조각은 [a-z0-9_]+, unmapped.<이름>은 이름 모양만 본다, 첫 조각은 scope 클래스의 최상위 속성이거나 확장 사전 속성,
// 나머지는 객체 타입을 따라 내려간다, 폐기된 속성·객체를 지나면 실패, 잎이 객체면 실패. 실패하면 이유를 돌려준다.
func (o *ocsfSchema) checkPath(path string, scope []*ocsfClass) string {
	parts := strings.Split(path, ".")
	for _, part := range parts {
		if !lowerIdent(part) {
			return fmt.Sprintf("ocsf_path %s의 조각은 [a-z0-9_]+이다", quote(path))
		}
	}
	if len(parts) > 1 && parts[0] == "unmapped" {
		if len(parts) != 2 {
			return fmt.Sprintf("unmapped 경로는 'unmapped.<이름>' 한 단계다: %s", quote(path))
		}
		return ""
	}
	typ, found, deprEverywhere := "", false, true
	for _, c := range scope {
		if t, ok := c.attributes[parts[0]]; ok {
			if !found {
				typ, found = t, true
			}
			deprEverywhere = deprEverywhere && c.deprAttrs[parts[0]]
		}
	}
	if !found {
		typ, found = o.extAttrs[parts[0]]
		deprEverywhere = false
	}
	if !found {
		return fmt.Sprintf("ocsf_path %s의 %s가 OCSF %s의 해당 클래스에도 자체 확장 사전에도 없다", quote(path), quote(parts[0]), o.version)
	}
	if deprEverywhere {
		return fmt.Sprintf("ocsf_path %s의 %s는 폐기된 속성이다", quote(path), quote(parts[0]))
	}
	for i := 1; i < len(parts); i++ {
		objName := strings.TrimSuffix(typ, "[]")
		attrs, ok := o.objects[objName]
		if !ok {
			return fmt.Sprintf("ocsf_path %s에서 %s는 객체가 아니다(타입 %s)", quote(path), quote(parts[i-1]), typ)
		}
		if o.deprObjects[objName] {
			return fmt.Sprintf("ocsf_path %s가 폐기된 객체 %s를 지난다", quote(path), objName)
		}
		next, ok := attrs[parts[i]]
		if !ok {
			return fmt.Sprintf("ocsf_path %s의 %s가 OCSF %s 객체 %s에 없다", quote(path), quote(parts[i]), o.version, objName)
		}
		if o.deprObjAttr[objName][parts[i]] {
			return fmt.Sprintf("ocsf_path %s의 %s는 객체 %s에서 폐기된 속성이다", quote(path), quote(parts[i]), objName)
		}
		typ = next
	}
	if _, isObject := o.objects[strings.TrimSuffix(typ, "[]")]; isObject {
		return fmt.Sprintf("ocsf_path %s가 값이 아니라 객체(%s)를 가리킨다. 잎 속성까지 적는다", quote(path), typ)
	}
	return ""
}

func lowerIdent(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') && c != '_' {
			return false
		}
	}
	return true
}
