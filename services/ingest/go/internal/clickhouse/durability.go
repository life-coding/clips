// INSERT 디스크 확정(fsync) 확인 (D7 할 일 4).
//
// 저장 소비자는 INSERT가 성공하면 그 구간의 Journal offset을 커밋한다. ClickHouse가 INSERT를 fsync하지 않으면(기본값) 전원·OS
// 장애 때 커밋한 구간을 잃는다 — Journal에서 다시 채우지 않는다. fsync는 MergeTree 설정이라 INSERT 단위로 켤 수 없고(쿼리
// 설정으로 주면 UNKNOWN_SETTING) 서버 설정으로 켠다(deploy/compose/clickhouse/config/config.d/02-insert-durability.xml).
// 여기서는 켜져 있는지 확인만 한다.
package clickhouse

import (
	"context"
	"fmt"
	"net/url"
	"strings"
)

// durabilitySettings는 INSERT를 디스크에 확정하는 데 필요한 MergeTree 설정이다. 모두 1이어야 한다.
var durabilitySettings = []string{"fsync_after_insert", "fsync_part_directory"}

// InsertDurabilityOff는 꺼져 있는(1이 아닌) 확정 설정 이름을 돌려준다. 비어 있으면 INSERT 응답 = 디스크 확정이다.
//
// 서버 기본값(system.merge_tree_settings)을 본다. 제품 DDL은 이 둘을 테이블 설정으로 덮어쓰지 않는다(create.sql SETTINGS).
func (w *Writer) InsertDurabilityOff(ctx context.Context) ([]string, error) {
	q := url.Values{}
	q.Set("query", "SELECT name, value FROM system.merge_tree_settings WHERE name IN {names:Array(String)} FORMAT TSV")
	q.Set("param_names", "['"+strings.Join(durabilitySettings, "','")+"']")
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return nil, fmt.Errorf("INSERT 확정 설정 확인: %w", err)
	}
	on := map[string]bool{}
	for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		name, value, ok := strings.Cut(line, "\t")
		if ok && value == "1" {
			on[name] = true
		}
	}
	var off []string
	for _, name := range durabilitySettings {
		if !on[name] {
			off = append(off, name)
		}
	}
	return off, nil
}
