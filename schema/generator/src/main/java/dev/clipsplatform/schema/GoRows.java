package dev.clipsplatform.schema;

import java.util.ArrayList;
import java.util.List;

/**
 * Go 선언 묶음을 gofmt와 같은 모양으로 찍는다.
 *
 * <p>gofmt는 const 묶음과 구조체 칸을 열 단위로 맞춘다. 생성 코드가 처음부터 그 모양이어야
 * {@code gofmt -l}이 조용하고, 생성물 최신성 검사도 gofmt 실행 없이 성립한다.
 */
final class GoRows {

    private final List<String[]> rows = new ArrayList<>();
    private final List<String> comments = new ArrayList<>();

    /**
     * 한 줄을 넣는다.
     *
     * @param comment {@code //}를 뺀 주석 본문. 빈 문자열이면 주석을 붙이지 않는다
     * @param cells   공백으로 가를 칸들 (예: {@code "FieldEventTime"}, {@code "FieldID"}, {@code "= 1"})
     */
    void add(String comment, String... cells) {
        rows.add(cells);
        comments.add(comment);
    }

    /** 열 너비를 맞춘 본문을 돌려준다. 각 줄은 {@code indent}로 시작한다. */
    String render(String indent) {
        int columnCount = rows.stream().mapToInt(cells -> cells.length).max().orElse(0);
        int[] widths = new int[columnCount];
        for (String[] cells : rows) {
            for (int i = 0; i < cells.length; i++) {
                widths[i] = Math.max(widths[i], cells[i].length());
            }
        }

        StringBuilder out = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            String[] cells = rows.get(r);
            StringBuilder line = new StringBuilder(indent);
            for (int i = 0; i < cells.length; i++) {
                boolean last = i == cells.length - 1;
                line.append(cells[i]);
                // 마지막 칸은 주석이 있을 때만 너비를 맞춘다. 줄 끝 공백을 남기지 않기 위해서다.
                boolean pad = !last || !comments.get(r).isEmpty();
                if (pad) {
                    line.append(" ".repeat(widths[i] - cells[i].length()));
                    line.append(' ');
                }
            }
            if (!comments.get(r).isEmpty()) {
                line.append("// ").append(comments.get(r));
            }
            out.append(line.toString().stripTrailing()).append('\n');
        }
        return out.toString();
    }
}
