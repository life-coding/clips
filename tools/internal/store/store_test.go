package store

import (
	"errors"
	"testing"
	"time"
)

func TestStore(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"", "../x", "A", "-a", "a/b", "a.b", string(make([]byte, 65))} {
		if err := s.Put(KindTargets, bad, 1); !errors.Is(err, ErrBadID) {
			t.Errorf("ID %q를 받았다: %v", bad, err)
		}
	}
	if err := s.Put(KindTargets, "lab-1", map[string]int{"port": 1}); err != nil {
		t.Fatal(err)
	}
	var v map[string]int
	if err := s.Get(KindTargets, "lab-1", &v); err != nil || v["port"] != 1 {
		t.Fatalf("읽기: %v %v", err, v)
	}
	if err := s.Get(KindTargets, "none", &v); !errors.Is(err, ErrNotFound) {
		t.Fatalf("없는 문서: %v", err)
	}
	list, _ := s.List(KindTargets)
	if len(list) != 1 || list[0].ID != "lab-1" {
		t.Fatalf("목록: %+v", list)
	}
	if id := s.NewID(KindTargets, "lab-", time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)); id != "lab-20260101-000000" {
		t.Fatalf("새 ID: %s", id)
	}
	if err := s.Delete(KindTargets, "lab-1"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CertPath("../etc/passwd"); err == nil {
		t.Fatal("경로가 든 인증서 이름을 받았다")
	}
}
