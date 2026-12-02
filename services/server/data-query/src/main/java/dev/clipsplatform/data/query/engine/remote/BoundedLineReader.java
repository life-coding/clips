package dev.clipsplatform.data.query.engine.remote;

// NDJSON 스트림을 줄 단위로 읽는다. 줄 크기 상한(remote-query.yaml S.7)을 읽는 도중에 지켜서
// 원격이 고장 나 끝없는 줄을 보내도 server 힙이 커지지 않게 한다.

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 상한 있는 줄 읽기. 스레드 안전하지 않다(검색 한 번에 하나).
 *
 * <p>버퍼를 줄마다 새로 만들지 않고 재사용한다.
 */
final class BoundedLineReader {

    private static final int READ_CHUNK = 64 * 1024;

    private final InputStream in;
    private final int maxLineBytes;
    private final byte[] chunk = new byte[READ_CHUNK];
    private int chunkPos;
    private int chunkLen;
    private byte[] line = new byte[4096];

    /** 줄이 상한을 넘었다. 어댑터가 {@code common.internal-error}로 바꾼다. */
    static final class LineTooLongException extends IOException {

        private static final long serialVersionUID = 1L;

        LineTooLongException(int maxLineBytes) {
            super("줄이 상한 " + maxLineBytes + "바이트를 넘었다");
        }
    }

    BoundedLineReader(InputStream in, int maxLineBytes) {
        this.in = in;
        this.maxLineBytes = maxLineBytes;
    }

    /**
     * 다음 줄을 UTF-8 문자열로 읽는다. 줄바꿈은 빼고 돌려준다.
     *
     * @return 다음 줄. 스트림이 끝났으면 {@code null}(끝난 뒤 남은 바이트가 없을 때만)
     * @throws LineTooLongException 줄이 상한을 넘었다
     * @throws IOException 읽기 실패 또는 줄바꿈 없이 끝난 줄
     */
    String readLine() throws IOException {
        int length = 0;
        while (true) {
            if (chunkPos == chunkLen) {
                chunkLen = in.read(chunk);
                chunkPos = 0;
                if (chunkLen < 0) {
                    chunkLen = 0;
                    if (length == 0) {
                        // 스트림 끝. null은 "더 없음"이다 (끝 줄 검사는 호출자가 한다).
                        return null;
                    }
                    // S.9: 줄은 \n으로 끝난다. 줄바꿈 없이 끊긴 마지막 조각은 잘린 응답이다.
                    throw new IOException("줄바꿈 없이 스트림이 끝났다");
                }
            }
            while (chunkPos < chunkLen) {
                byte b = chunk[chunkPos++];
                if (b == '\n') {
                    return new String(line, 0, length, StandardCharsets.UTF_8);
                }
                if (length == maxLineBytes) {
                    throw new LineTooLongException(maxLineBytes);
                }
                if (length == line.length) {
                    line = Arrays.copyOf(line, Math.min(maxLineBytes, line.length * 2));
                }
                line[length++] = b;
            }
        }
    }
}
