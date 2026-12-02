package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * {@code .idx}에 항목을 덧붙인다 ({@code spec/journal/segment-format.md} §5). Go {@code indexWriter}.
 *
 * <p>{@code .idx}가 {@code .seg}보다 앞서가면 안 된다. 그래서 writer는 블록을 fdatasync한 <b>뒤에만</b>
 * {@link #append}를 부른다. 뒤처지는 것은 허용된다(재생성으로 메운다).
 *
 * <p>동시성 보호가 없다. 소유자인 {@link JournalWriter}가 자기 잠금 안에서만 쓴다.
 */
final class IndexFileWriter {

    private final Path path;
    private final FileChannel channel;
    private long writePos;
    private ByteBuffer wrapped = ByteBuffer.allocate(0);

    private IndexFileWriter(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    /**
     * {@code .idx}를 새로(또는 다시) 만든다. 기존 내용을 버린다(TRUNCATE) — 새 세그먼트와 색인 재생성 둘 다
     * "지금 아는 것이 전부"가 맞다.
     */
    static IndexFileWriter create(Path path, long baseOffset, List<IndexEntry> entries) throws IOException {
        FileChannel channel;
        try {
            channel = DurableFiles.open(path, Set.of(
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
        } catch (IOException e) {
            throw new IOException("색인 %s 생성 실패: %s".formatted(path, e.getMessage()), e);
        }
        IndexFileWriter writer = new IndexFileWriter(path, channel);
        try {
            byte[] header = new byte[SegmentFormat.INDEX_HEADER_LEN];
            FormatEncoder.indexHeader(header, baseOffset, new CRC32C());
            DurableFiles.writeFully(channel, ByteBuffer.wrap(header), 0);
            writer.writePos = SegmentFormat.INDEX_HEADER_LEN;
            if (!entries.isEmpty()) {
                byte[] body = new byte[entries.size() * SegmentFormat.INDEX_ENTRY_LEN];
                for (int i = 0; i < entries.size(); i++) {
                    FormatEncoder.indexEntry(body, i * SegmentFormat.INDEX_ENTRY_LEN, entries.get(i));
                }
                writer.append(body, body.length);
            }
            DurableFiles.syncDir(DurableFiles.parentOf(path));
        } catch (IOException e) {
            // 파생 파일이라 반쯤 남아도 다음에 재생성된다. 핸들만 닫고 원인을 올린다.
            try {
                channel.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        return writer;
    }

    /**
     * 인코딩된 항목들을 한 번의 쓰기로 덧붙이고 지속시킨다. 항목이 40바이트뿐이라 블록마다 쓰면 작은 쓰기가
     * 여러 번 생긴다.
     *
     * @param entries {@link FormatEncoder#indexEntry}로 인코딩된 항목들
     * @param length 쓸 바이트 수(항목 길이의 배수)
     */
    void append(byte[] entries, int length) throws IOException {
        if (length == 0) {
            return;
        }
        if (wrapped.array() != entries) {
            // 버퍼가 바뀔 때만(커질 때) 감싼다. 평소에는 할당이 없다.
            wrapped = ByteBuffer.wrap(entries);
        }
        wrapped.clear().limit(length);
        try {
            DurableFiles.writeFully(channel, wrapped, writePos);
            DurableFiles.datasync(channel);
        } catch (IOException e) {
            throw new IOException("색인 %s 쓰기(위치 %d, %d바이트) 실패: %s"
                    .formatted(path, writePos, length, e.getMessage()), e);
        }
        writePos += length;
    }

    void close() throws IOException {
        try {
            channel.close();
        } catch (IOException e) {
            throw new IOException("색인 %s 닫기 실패: %s".formatted(path, e.getMessage()), e);
        }
    }
}
