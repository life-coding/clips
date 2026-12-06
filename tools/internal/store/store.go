// Package store는 도구의 데이터 디렉터리다: 저장한 대상·사용자 템플릿·시나리오·실행 이력·인증서.
//
//	<dir>/targets/<id>.json
//	<dir>/templates/<id>.json      사용자 템플릿(user:<id>)
//	<dir>/scenarios/<id>.json
//	<dir>/runs/<id>.json           실행 기록(최근 MaxRuns개)
//	<dir>/certs/                   대상 TLS CA 파일(사람이 넣는다)
//	<dir>/tls/server.{crt,key}     화면 HTTPS 자체 서명 인증서(처음 시작 때 만든다)
//
// 파일 이름은 사용자 입력으로 만들지 않는다. ID는 IDPattern만 받는다(경로 조작 방지,
// docs/coding-rules.md §3.1). 쓰기는 임시 파일 + 이름 바꾸기로 원자적이다.
//
// 스레드 안전하다(한 프로세스 안). 여러 프로세스가 같은 디렉터리를 쓰는 것은 막지 않는다 —
// 도구 하나에 데이터 디렉터리 하나를 쓴다.
package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// 종류별 하위 디렉터리.
const (
	KindTargets   = "targets"
	KindTemplates = "templates"
	KindScenarios = "scenarios"
	KindRuns      = "runs"
	dirCerts      = "certs"
	dirTLS        = "tls"
)

// MaxRuns는 보관하는 실행 기록 수다. 넘으면 오래된 것부터 지운다.
const MaxRuns = 500

// 읽는 파일 크기 상한. 실행 기록은 하루치 1초 표본(86,400개)이 들어가 크다.
const (
	maxDocBytes = 4 << 20
	maxRunBytes = 64 << 20
)

// ErrNotFound는 그 ID의 문서가 없다는 뜻이다.
var ErrNotFound = errors.New("없다")

// ErrBadID는 ID가 IDPattern에 맞지 않는다는 뜻이다.
var ErrBadID = errors.New("ID는 영소문자·숫자로 시작하는 64자 이하의 [a-z0-9_-]다")

// Store는 데이터 디렉터리 하나다.
type Store struct {
	root string
	mu   sync.Mutex
}

// Open은 데이터 디렉터리를 연다. 없으면 만든다(0700 — 이력에 대상 주소가 있다).
func Open(dir string) (*Store, error) {
	abs, err := filepath.Abs(dir)
	if err != nil {
		return nil, fmt.Errorf("데이터 디렉터리 %s: %w", dir, err)
	}
	for _, sub := range []string{KindTargets, KindTemplates, KindScenarios, KindRuns, dirCerts, dirTLS} {
		if err := os.MkdirAll(filepath.Join(abs, sub), 0o700); err != nil {
			return nil, fmt.Errorf("데이터 디렉터리 %s 만들기: %w", abs, err)
		}
	}
	return &Store{root: abs}, nil
}

// Root는 데이터 디렉터리의 절대 경로다.
func (s *Store) Root() string { return s.root }

// ValidID는 저장 ID 규칙(^[a-z0-9][a-z0-9_-]{0,63}$)에 맞는지 본다. 정규식을 쓰지 않는다.
func ValidID(id string) bool {
	if id == "" || len(id) > 64 {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		ok := c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || (i > 0 && (c == '_' || c == '-'))
		if !ok {
			return false
		}
	}
	return true
}

func (s *Store) path(kind, id string) (string, error) {
	if !ValidID(id) {
		return "", ErrBadID
	}
	return filepath.Join(s.root, kind, id+".json"), nil
}

// Put은 문서를 원자적으로 쓴다.
func (s *Store) Put(kind, id string, v any) error {
	p, err := s.path(kind, id)
	if err != nil {
		return err
	}
	raw, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return fmt.Errorf("%s/%s 직렬화: %w", kind, id, err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return writeAtomic(p, raw)
}

func writeAtomic(p string, raw []byte) error {
	tmp, err := os.CreateTemp(filepath.Dir(p), ".tmp-*")
	if err != nil {
		return fmt.Errorf("%s 쓰기: %w", p, err)
	}
	name := tmp.Name()
	_, werr := tmp.Write(raw)
	serr := tmp.Sync()
	cerr := tmp.Close()
	if err := errors.Join(werr, serr, cerr); err != nil {
		_ = os.Remove(name) //nolint:errcheck // 쓰기가 이미 실패했다. 남은 임시 파일 정리일 뿐이다
		return fmt.Errorf("%s 쓰기: %w", p, err)
	}
	if err := os.Rename(name, p); err != nil {
		_ = os.Remove(name) //nolint:errcheck // 위와 같다
		return fmt.Errorf("%s 쓰기: %w", p, err)
	}
	return nil
}

// Get은 문서를 읽어 v에 넣는다. 없으면 ErrNotFound.
func (s *Store) Get(kind, id string, v any) error {
	p, err := s.path(kind, id)
	if err != nil {
		return err
	}
	limit := int64(maxDocBytes)
	if kind == KindRuns {
		limit = maxRunBytes
	}
	f, err := os.Open(p) //nolint:gosec // p는 검증한 ID로만 만든다(경로 조작 불가)
	if errors.Is(err, fs.ErrNotExist) {
		return ErrNotFound
	}
	if err != nil {
		return fmt.Errorf("%s/%s 읽기: %w", kind, id, err)
	}
	defer func() { _ = f.Close() }() //nolint:errcheck // 읽기 전용 파일이다
	raw, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return fmt.Errorf("%s/%s 읽기: %w", kind, id, err)
	}
	if int64(len(raw)) > limit {
		return fmt.Errorf("%s/%s: %d바이트 상한을 넘는다", kind, id, limit)
	}
	if err := json.Unmarshal(raw, v); err != nil {
		return fmt.Errorf("%s/%s: %w", kind, id, err)
	}
	return nil
}

// Exists는 문서가 있는지 본다.
func (s *Store) Exists(kind, id string) bool {
	p, err := s.path(kind, id)
	if err != nil {
		return false
	}
	_, err = os.Stat(p)
	return err == nil
}

// Delete는 문서를 지운다. 없으면 ErrNotFound.
func (s *Store) Delete(kind, id string) error {
	p, err := s.path(kind, id)
	if err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := os.Remove(p); errors.Is(err, fs.ErrNotExist) {
		return ErrNotFound
	} else if err != nil {
		return fmt.Errorf("%s/%s 지우기: %w", kind, id, err)
	}
	return nil
}

// Entry는 목록의 항목 하나다.
type Entry struct {
	ID      string
	ModTime time.Time
}

// List는 종류의 문서 ID를 최근 수정 순서로 돌려준다. 규칙에 맞지 않는 파일 이름은 무시한다.
func (s *Store) List(kind string) ([]Entry, error) {
	des, err := os.ReadDir(filepath.Join(s.root, kind))
	if err != nil {
		return nil, fmt.Errorf("%s 목록: %w", kind, err)
	}
	out := make([]Entry, 0, len(des))
	for _, d := range des {
		name := d.Name()
		if d.IsDir() || !strings.HasSuffix(name, ".json") {
			continue
		}
		id := strings.TrimSuffix(name, ".json")
		if !ValidID(id) {
			continue
		}
		info, err := d.Info()
		if err != nil {
			continue // 목록을 읽는 사이 지워진 파일이다
		}
		out = append(out, Entry{ID: id, ModTime: info.ModTime()})
	}
	sort.Slice(out, func(i, j int) bool {
		if !out[i].ModTime.Equal(out[j].ModTime) {
			return out[i].ModTime.After(out[j].ModTime)
		}
		return out[i].ID > out[j].ID
	})
	return out, nil
}

// PruneRuns는 실행 기록을 MaxRuns개만 남긴다(오래된 것부터 지운다). keep은 지우지 않는다.
func (s *Store) PruneRuns(keep string) error {
	list, err := s.List(KindRuns)
	if err != nil {
		return err
	}
	for i := MaxRuns; i < len(list); i++ {
		if list[i].ID == keep {
			continue
		}
		if err := s.Delete(KindRuns, list[i].ID); err != nil && !errors.Is(err, ErrNotFound) {
			return err
		}
	}
	return nil
}

// CertPath는 certs/ 안의 파일 경로다. name은 경로 구분자 없는 파일 이름이어야 한다.
func (s *Store) CertPath(name string) (string, error) {
	if name == "" || strings.ContainsAny(name, `/\`) || strings.HasPrefix(name, ".") || len(name) > 128 {
		return "", fmt.Errorf("인증서 파일 이름 %q는 certs/ 안의 파일 이름이어야 한다", name)
	}
	return filepath.Join(s.root, dirCerts, name), nil
}

// TLSPaths는 화면 HTTPS 자체 서명 인증서·키의 경로다.
func (s *Store) TLSPaths() (crt, key string) {
	return filepath.Join(s.root, dirTLS, "server.crt"), filepath.Join(s.root, dirTLS, "server.key")
}

// Writable은 데이터 디렉터리에 쓸 수 있는지 본다.
func (s *Store) Writable() bool {
	f, err := os.CreateTemp(s.root, ".probe-*")
	if err != nil {
		return false
	}
	name := f.Name()
	_ = f.Close()       //nolint:errcheck // 쓰기 가능 여부만 본다
	_ = os.Remove(name) //nolint:errcheck // 위와 같다
	return true
}

// NewID는 시각 기반의 정렬되는 ID를 만든다(실행 ID). 같은 초에 겹치면 뒤에 번호를 붙인다.
func (s *Store) NewID(kind, prefix string, now time.Time) string {
	base := prefix + now.UTC().Format("20060102-150405")
	id := base
	for n := 2; s.Exists(kind, id); n++ {
		id = fmt.Sprintf("%s-%d", base, n)
	}
	return id
}
