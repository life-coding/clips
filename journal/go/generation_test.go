package journal

import (
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// TestGeneration은 세대 파일 규칙(segment-format.md §8.1)을 본다: 처음 열 때 만들고 다시 열어도 같다, performance
// 모드는 두 자리에 같게 둔다, 지우면(Journal 재생성) 새 값이다, 깨지면 새 값으로 바꾸고 경고한다, 두 자리가 다르면
// 디스크(spill) 값을 쓴다.
func TestGeneration(t *testing.T) {
	env := newTestEnv(t)
	open := func() format.Generation {
		t.Helper()
		w, err := OpenWriter(env.cfg)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Append(&Record{RecvTimeUs: 1, Raw: []byte("x")}); err != nil {
			t.Fatal(err)
		}
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
		return w.Generation()
	}
	primary := filepath.Join(env.root, format.StreamReceived, generationFile)
	spill := filepath.Join(env.spill, format.StreamReceived, generationFile)

	g1 := open()
	if g1.IsZero() {
		t.Fatal("세대가 비었다")
	}
	if g := open(); g != g1 {
		t.Fatalf("다시 열었는데 세대가 바뀌었다: %s → %s", g1, g)
	}
	read, err := ReadGeneration(env.cfg)
	if err != nil || read != g1 {
		t.Fatalf("ReadGeneration %s %v", read, err)
	}
	a, _ := os.ReadFile(primary)
	b, _ := os.ReadFile(spill)
	if string(a) != string(b) || len(a) != format.GenerationLen {
		t.Fatal("performance 모드의 두 자리가 같지 않다")
	}

	// primary(tmpfs)가 비어도 디스크 값이 남는다.
	if err := os.Remove(primary); err != nil {
		t.Fatal(err)
	}
	if g := open(); g != g1 {
		t.Fatalf("primary를 잃은 뒤 세대 %s, 기대 %s(spill 값)", g, g1)
	}

	// 두 자리가 다르면 디스크 값.
	other := format.Generation{9, 9, 9}
	var buf [format.GenerationLen]byte
	_ = other.Marshal(buf[:])
	if err := os.WriteFile(primary, buf[:], 0o640); err != nil {
		t.Fatal(err)
	}
	if g := open(); g != g1 {
		t.Fatalf("두 자리가 다를 때 %s, 기대 spill 값 %s", g, g1)
	}

	// 둘 다 깨지면 새 세대 + 경고(빠짐보다 중복).
	for _, p := range []string{primary, spill} {
		if err := os.WriteFile(p, []byte("garbage-garbage-garbage-garbage!"), 0o640); err != nil {
			t.Fatal(err)
		}
	}
	g2 := open()
	if g2 == g1 || g2.IsZero() {
		t.Fatalf("깨진 세대를 바꾸지 않았다: %s", g2)
	}
	if env.warns.countContaining("새 세대를 만들었다") == 0 {
		t.Fatal("새 세대 경고가 없다")
	}

	// 스트림을 통째로 지우면(Journal 재생성) 새 세대다.
	for _, d := range []string{env.root, env.spill} {
		if err := os.RemoveAll(d); err != nil {
			t.Fatal(err)
		}
	}
	if g3 := open(); g3 == g2 || g3 == g1 {
		t.Fatal("새 Journal인데 세대가 같다")
	}
}

// TestReaderGenerationMissing은 세대 파일이 없으면 reader가 세대를 모른다고 답하는지 본다(런너는 소비를 시작하지 않는다).
func TestReaderGenerationMissing(t *testing.T) {
	env := newTestEnv(t)
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatal(err)
	}
	if cerr := w.Close(); cerr != nil {
		t.Fatal(cerr)
	}
	r, err := OpenReader(env.cfg, ReaderConfig{Consumer: "store"})
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if g, err := r.Generation(); err != nil || g != w.Generation() {
		t.Fatalf("reader 세대 %s %v", g, err)
	}
	for _, p := range []string{filepath.Join(env.root, format.StreamReceived, generationFile),
		filepath.Join(env.spill, format.StreamReceived, generationFile)} {
		_ = os.Remove(p)
	}
	if _, err := r.Generation(); !errors.Is(err, ErrNoGeneration) {
		t.Fatalf("세대 파일이 없는데 %v", err)
	}
}
