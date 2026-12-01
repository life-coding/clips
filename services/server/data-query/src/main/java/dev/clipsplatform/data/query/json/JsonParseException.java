package dev.clipsplatform.data.query.json;

/** JSON 본문을 읽을 수 없다. 위치를 함께 담는다. */
public final class JsonParseException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int line;
    private final int column;

    JsonParseException(String message, int line, int column) {
        super(message + " (줄 " + line + ", 열 " + column + ")");
        this.line = line;
        this.column = column;
    }

    /** 1부터 세는 줄 번호. */
    public int line() {
        return line;
    }

    /** 1부터 세는 열 번호. */
    public int column() {
        return column;
    }
}
