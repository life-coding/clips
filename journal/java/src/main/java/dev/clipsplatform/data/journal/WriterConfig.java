package dev.clipsplatform.data.journal;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@link JournalWriter} 하나(스트림 하나)의 설정. Go {@code journal.Config}의 Java 번역이다
 * ({@code journal/go/config.go}, {@code settings.go}).
 *
 * <p><b>키 이름·기본값·검증 규칙이 Go와 같다.</b> 두 writer가 같은 설정 파일로 같은 세그먼트를
 * 만들어야 ingest 언어 비교(D1)가 같은 조건이 된다. 키 목록은 {@code journal/README.md} §2.
 *
 * <p>검증은 <b>파일을 하나도 건드리기 전에</b> 끝낸다({@link Builder#build()}). 잘못된 정렬 값이나 블록보다
 * 작은 세그먼트는 읽을 수 없는 세그먼트를 만들기 때문이다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class WriterConfig {

    /** 모든 journal 설정 키의 앞머리 (ADR-0008). 제품명을 쓰지 않는다. */
    public static final String KEY_PREFIX = "data.journal.";

    public static final String KEY_ROOT = KEY_PREFIX + "root";
    public static final String KEY_SPILL_ROOT = KEY_PREFIX + "spill_root";
    public static final String KEY_MODE = KEY_PREFIX + "mode";
    public static final String KEY_SEGMENT_BYTES = KEY_PREFIX + "segment_bytes";
    public static final String KEY_BLOCK_BYTES = KEY_PREFIX + "block_bytes";
    public static final String KEY_WRITE_ALIGN_BYTES = KEY_PREFIX + "write_align_bytes";
    public static final String KEY_COMPRESSION = KEY_PREFIX + "compression";
    public static final String KEY_MAX_RECORD_BYTES = KEY_PREFIX + "max_record_bytes";
    public static final String KEY_COMMIT_INTERVAL = KEY_PREFIX + "commit_interval";
    public static final String KEY_COMMIT_BYTES = KEY_PREFIX + "commit_bytes";
    public static final String KEY_POLL_INTERVAL = KEY_PREFIX + "poll_interval";
    public static final String KEY_RETENTION_INTERVAL = KEY_PREFIX + "retention_interval";
    public static final String KEY_MIN_RETENTION = KEY_PREFIX + "min_retention";
    public static final String KEY_PRIMARY_MAX_BYTES = KEY_PREFIX + "primary_max_bytes";
    public static final String KEY_SPILL_MAX_BYTES = KEY_PREFIX + "spill_max_bytes";
    public static final String KEY_SPILL_HIGH_RATIO = KEY_PREFIX + "spill_high_ratio";
    public static final String KEY_SPILL_LOW_RATIO = KEY_PREFIX + "spill_low_ratio";
    public static final String KEY_REQUIRED_CONSUMERS = KEY_PREFIX + "required_consumers";

    /** 스트림별 덮어쓰기 키의 앞머리: {@code data.journal.streams.<stream>.<키>}. */
    public static final String KEY_STREAMS_PREFIX = KEY_PREFIX + "streams.";

    // 기본값. Go config.go의 Default* 상수와 같다. 이유는 그 주석에 있다.

    /** group commit 간격 (docs/architecture.md §4.3이 허용하는 100ms~1s의 가운데). */
    public static final Duration DEFAULT_COMMIT_INTERVAL = Duration.ofMillis(200);

    /** 간격 전에 commit을 당기는 지속되지 않은 바이트 양. */
    public static final long DEFAULT_COMMIT_BYTES = 8L << 20;

    /** reader가 head를 다시 읽는 간격 (§8 권고 20~100ms의 가운데). */
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(50);

    /** spill·삭제를 돌리는 간격. */
    public static final Duration DEFAULT_RETENTION_INTERVAL = Duration.ofSeconds(1);

    /** spill 시작 비율 ({@code streams.md} §3.2: 70%). */
    public static final double DEFAULT_SPILL_HIGH_RATIO = 0.70;

    /** spill 중지 비율 ({@code streams.md} §3.2: 50%). */
    public static final double DEFAULT_SPILL_LOW_RATIO = 0.50;

    /** 세그먼트가 어디 사는지 (docs/architecture.md §4.3, {@code segment-format.md} §2.1). */
    public enum Mode {
        /** tmpfs에 두고 차오르면 sealed 세그먼트를 디스크로 넘긴다. 기본값. */
        PERFORMANCE("performance"),
        /** 항상 디스크에 둔다. spill이 없다. */
        DURABLE("durable");

        private final String key;

        Mode(String key) {
            this.key = key;
        }

        /** 설정 값 문자열. */
        public String key() {
            return key;
        }

        @Override
        public String toString() {
            return key;
        }
    }

    private final Path root;
    private final Path spillRoot;
    private final String stream;
    private final Mode mode;
    private final long segmentBytes;
    private final int blockBytes;
    private final int writeAlignBytes;
    private final int compression;
    private final int maxRecordBytes;
    private final Duration commitInterval;
    private final long commitBytes;
    private final Duration pollInterval;
    private final Duration minRetention;
    private final Duration retentionInterval;
    private final long primaryMaxBytes;
    private final long spillMaxBytes;
    private final double spillHighRatio;
    private final double spillLowRatio;
    private final List<String> requiredConsumers;
    private final System.Logger logger;
    private final Clock clock;
    private final java.util.function.Supplier<byte[]> generationSource;

    private WriterConfig(Builder b) {
        this.root = b.root;
        this.spillRoot = b.spillRoot;
        this.stream = b.stream;
        this.mode = b.mode == null ? Mode.PERFORMANCE : b.mode;
        this.segmentBytes = b.segmentBytes == 0 ? SegmentFormat.DEFAULT_SEGMENT_BYTES : b.segmentBytes;
        this.blockBytes = b.blockBytes == 0 ? SegmentFormat.DEFAULT_BLOCK_BYTES : b.blockBytes;
        this.writeAlignBytes =
                b.writeAlignBytes == 0 ? SegmentFormat.DEFAULT_WRITE_ALIGN_BYTES : b.writeAlignBytes;
        this.compression = b.compression;
        this.maxRecordBytes =
                b.maxRecordBytes == 0 ? SegmentFormat.DEFAULT_MAX_RECORD_BYTES : b.maxRecordBytes;
        this.commitInterval = orDefault(b.commitInterval, DEFAULT_COMMIT_INTERVAL);
        this.commitBytes = b.commitBytes == 0 ? DEFAULT_COMMIT_BYTES : b.commitBytes;
        this.pollInterval = orDefault(b.pollInterval, DEFAULT_POLL_INTERVAL);
        this.retentionInterval = orDefault(b.retentionInterval, DEFAULT_RETENTION_INTERVAL);
        this.minRetention = orDefault(b.minRetention, minRetentionFor(b.stream));
        this.primaryMaxBytes = b.primaryMaxBytes;
        this.spillMaxBytes = b.spillMaxBytes;
        this.spillHighRatio = b.spillHighRatio == 0 ? DEFAULT_SPILL_HIGH_RATIO : b.spillHighRatio;
        this.spillLowRatio = b.spillLowRatio == 0 ? DEFAULT_SPILL_LOW_RATIO : b.spillLowRatio;
        this.requiredConsumers =
                b.requiredConsumers == null ? requiredConsumersFor(b.stream) : List.copyOf(b.requiredConsumers);
        this.logger = b.logger == null ? System.getLogger(JournalWriter.class.getName()) : b.logger;
        this.clock = b.clock == null ? Clock.systemUTC() : b.clock;
        this.generationSource = b.generationSource;
    }

    private static Duration orDefault(Duration v, Duration fallback) {
        return v == null || v.isZero() ? fallback : v;
    }

    /**
     * 스트림의 {@code min_retention} 기본값 (Go {@code MinRetentionFor}, C1이 정한 미결정 S3).
     * {@code received} 10분, {@code event} 1시간. 바닥값이고 천장은 바이트 한도가 정한다.
     */
    public static Duration minRetentionFor(String stream) {
        return JournalNames.STREAM_EVENT.equals(stream) ? Duration.ofHours(1) : Duration.ofMinutes(10);
    }

    /**
     * 일반 삭제를 막는 필수 소비자 (Go {@code RequiredConsumersFor}, {@code streams.md} §2).
     * {@code event}에서 archive는 미결정 S1이라 넣지 않는다.
     */
    public static List<String> requiredConsumersFor(String stream) {
        if (JournalNames.STREAM_EVENT.equals(stream)) {
            return List.of(JournalNames.CONSUMER_STORE);
        }
        return List.of(JournalNames.CONSUMER_STORE, JournalNames.CONSUMER_ARCHIVE);
    }

    /** 스트림별 {@code min_retention} 키: {@code data.journal.streams.<stream>.min_retention}. */
    public static String minRetentionKeyFor(String stream) {
        return KEY_STREAMS_PREFIX + stream + ".min_retention";
    }

    /** 빈 빌더. {@code root}와 {@code stream}만 채우면 나머지는 기본값이다. */
    public static Builder builder(Path root, String stream) {
        return new Builder().root(root).stream(stream);
    }

    /**
     * 설정 맵에서 스트림 하나의 설정을 만든다 (Go {@code LoadConfig}와 같은 규칙).
     *
     * <p>없는 키는 기본값이다. {@code data.journal.*} 밖의 키는 무시한다(다른 도메인의 키가 같이 들어 있는
     * 전체 설정이다). {@code data.journal.*}인데 목록에 없는 키는 <b>오타로 보고 거절한다.</b>
     *
     * <p>값 형식: 기간은 Go 기간 문자열({@code 200ms}, {@code 10m}, {@code 1h30m}), 바이트는 정수 또는 단위
     * 접미어({@code 256MiB}, {@code 8MB}), 압축은 {@code none}·{@code lz4}, 소비자 목록은 쉼표 구분이다.
     *
     * @throws IllegalArgumentException 키나 값이 잘못됐을 때. 메시지에 키 이름이 들어간다
     */
    public static WriterConfig fromSettings(String stream, Map<String, String> settings) {
        checkUnknownKeys(stream, settings);
        Builder b = new Builder().stream(stream);
        String v;
        if ((v = get(settings, KEY_ROOT)) != null) {
            b.root(Path.of(v));
        }
        if ((v = get(settings, KEY_SPILL_ROOT)) != null) {
            b.spillRoot(Path.of(v));
        }
        if ((v = get(settings, KEY_MODE)) != null) {
            b.mode(parseMode(v));
        }
        b.segmentBytes(SettingValues.bytes(settings, KEY_SEGMENT_BYTES));
        long block = SettingValues.bytes(settings, KEY_BLOCK_BYTES);
        if (block > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("journal: %s=%d가 너무 크다".formatted(KEY_BLOCK_BYTES, block));
        }
        b.blockBytes((int) block);
        long align = SettingValues.bytes(settings, KEY_WRITE_ALIGN_BYTES);
        // u32 칸에 들어가야 한다(세그먼트 헤더 off 36). Go와 같은 상한이다.
        if (align > (1L << 31)) {
            throw new IllegalArgumentException("journal: %s=%d는 u32 범위를 넘는다".formatted(KEY_WRITE_ALIGN_BYTES, align));
        }
        b.writeAlignBytes((int) align);
        long maxRecord = SettingValues.bytes(settings, KEY_MAX_RECORD_BYTES);
        if (maxRecord > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("journal: %s=%d가 너무 크다".formatted(KEY_MAX_RECORD_BYTES, maxRecord));
        }
        b.maxRecordBytes((int) maxRecord);
        // 압축 기본값은 LZ4다(Go LoadConfig와 같다). COMPRESSION_NONE이 0이라 Builder의
        // 초기값만으로는 "미설정"과 "none을 달라"를 가를 수 없어 키가 있는지로 가른다.
        b.compression(SegmentFormat.COMPRESSION_LZ4);
        if ((v = get(settings, KEY_COMPRESSION)) != null) {
            b.compression(parseCompression(v));
        }
        b.commitInterval(SettingValues.duration(settings, KEY_COMMIT_INTERVAL));
        b.commitBytes(SettingValues.bytes(settings, KEY_COMMIT_BYTES));
        b.pollInterval(SettingValues.duration(settings, KEY_POLL_INTERVAL));
        b.retentionInterval(SettingValues.duration(settings, KEY_RETENTION_INTERVAL));
        // 스트림별 min_retention이 전역보다 우선한다 (미결정 S3).
        b.minRetention(SettingValues.duration(settings, KEY_MIN_RETENTION));
        String streamKey = minRetentionKeyFor(stream);
        if (get(settings, streamKey) != null) {
            b.minRetention(SettingValues.duration(settings, streamKey));
        }
        b.primaryMaxBytes(SettingValues.bytes(settings, KEY_PRIMARY_MAX_BYTES));
        b.spillMaxBytes(SettingValues.bytes(settings, KEY_SPILL_MAX_BYTES));
        b.spillHighRatio(SettingValues.ratio(settings, KEY_SPILL_HIGH_RATIO));
        b.spillLowRatio(SettingValues.ratio(settings, KEY_SPILL_LOW_RATIO));
        if ((v = get(settings, KEY_REQUIRED_CONSUMERS)) != null) {
            // Go LoadConfig와 같게: 값이 빈 문자열이면 키가 없는 것으로 본다(기본값). "," 처럼 항목이
            // 없는 목록을 주면 "필수 소비자 없음"이 된다.
            List<String> names = new ArrayList<>();
            for (String name : v.split(",", -1)) {
                if (!name.isBlank()) {
                    names.add(name.strip());
                }
            }
            b.requiredConsumers(names);
        }
        return b.build();
    }

    private static String get(Map<String, String> settings, String key) {
        String v = settings.get(key);
        if (v == null) {
            return null;
        }
        v = v.strip();
        return v.isEmpty() ? null : v;
    }

    private static Mode parseMode(String v) {
        for (Mode m : Mode.values()) {
            if (m.key.equals(v)) {
                return m;
            }
        }
        throw new IllegalArgumentException(
                "journal: %s=%s는 performance 또는 durable이어야 한다".formatted(KEY_MODE, quote(v)));
    }

    private static int parseCompression(String v) {
        return switch (v) {
            case "none" -> SegmentFormat.COMPRESSION_NONE;
            case "lz4" -> SegmentFormat.COMPRESSION_LZ4;
            // 형식에는 있지만 v0 구현에는 없다. build()가 같은 이유로 거절한다.
            case "zstd" -> SegmentFormat.COMPRESSION_ZSTD;
            default -> throw new IllegalArgumentException(
                    "journal: %s=%s는 모르는 값이다. none 또는 lz4".formatted(KEY_COMPRESSION, quote(v)));
        };
    }

    private static List<String> knownKeys() {
        return List.of(
                KEY_ROOT, KEY_SPILL_ROOT, KEY_MODE,
                KEY_SEGMENT_BYTES, KEY_BLOCK_BYTES, KEY_WRITE_ALIGN_BYTES, KEY_COMPRESSION, KEY_MAX_RECORD_BYTES,
                KEY_COMMIT_INTERVAL, KEY_COMMIT_BYTES, KEY_POLL_INTERVAL, KEY_RETENTION_INTERVAL,
                KEY_MIN_RETENTION,
                KEY_PRIMARY_MAX_BYTES, KEY_SPILL_MAX_BYTES, KEY_SPILL_HIGH_RATIO, KEY_SPILL_LOW_RATIO,
                KEY_REQUIRED_CONSUMERS);
    }

    private static void checkUnknownKeys(String stream, Map<String, String> settings) {
        Set<String> known = new HashSet<>(knownKeys());
        // 스트림별 키는 정의된 모든 스트림에 대해 허용한다. 다른 스트림의 키가 같은 맵에 있는 것은 정상이다.
        known.add(minRetentionKeyFor(JournalNames.STREAM_RECEIVED));
        known.add(minRetentionKeyFor(JournalNames.STREAM_EVENT));
        known.add(minRetentionKeyFor(stream));
        for (String key : settings.keySet()) {
            if (key.startsWith(KEY_PREFIX) && !known.contains(key)) {
                throw new IllegalArgumentException(
                        "journal: 모르는 설정 키 %s (오타인가? 목록은 journal/README.md)".formatted(quote(key)));
            }
        }
    }

    /** 오류 메시지에 설정 값을 넣을 때 제어문자를 이스케이프한다(로그 위조 방지, coding-rules §3.2). */
    static String quote(String v) {
        StringBuilder out = new StringBuilder(v.length() + 2).append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '"' || c == '\\') {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }

    // --- 접근자 -----------------------------------------------------------------

    /** {@code <stream>/}을 담는 디렉터리. performance 모드에서는 tmpfs. */
    public Path root() {
        return root;
    }

    /** sealed 세그먼트가 옮겨 갈 디스크 디렉터리. durable 모드에서는 {@code null}. */
    public Path spillRoot() {
        return mode == Mode.PERFORMANCE ? spillRoot : null;
    }

    public String stream() {
        return stream;
    }

    public Mode mode() {
        return mode;
    }

    public long segmentBytes() {
        return segmentBytes;
    }

    public int blockBytes() {
        return blockBytes;
    }

    public int writeAlignBytes() {
        return writeAlignBytes;
    }

    /** 새 블록의 코덱({@link SegmentFormat#COMPRESSION_NONE} 또는 {@code COMPRESSION_LZ4}). */
    public int compression() {
        return compression;
    }

    public int maxRecordBytes() {
        return maxRecordBytes;
    }

    public Duration commitInterval() {
        return commitInterval;
    }

    public long commitBytes() {
        return commitBytes;
    }

    /** reader가 head를 다시 읽는 간격. writer는 쓰지 않고, 같은 설정으로 reader를 만들 때 쓴다. */
    public Duration pollInterval() {
        return pollInterval;
    }

    public Duration minRetention() {
        return minRetention;
    }

    public Duration retentionInterval() {
        return retentionInterval;
    }

    /** primary 안에서 이 스트림이 쓸 수 있는 바이트 한도. 0이면 파일시스템 전체 용량을 본다. */
    public long primaryMaxBytes() {
        return primaryMaxBytes;
    }

    /** spill 안에서의 한도. 0이면 파일시스템 용량을 본다. */
    public long spillMaxBytes() {
        return spillMaxBytes;
    }

    public double spillHighRatio() {
        return spillHighRatio;
    }

    public double spillLowRatio() {
        return spillLowRatio;
    }

    public List<String> requiredConsumers() {
        // 이미 불변 목록이라 List.copyOf는 같은 객체를 돌려준다(복사 비용이 없다).
        return List.copyOf(requiredConsumers);
    }

    /** 명세가 요구하는 경고(버린 꼬리, 강제 삭제, 되돌린 offset)를 받는다. */
    public System.Logger logger() {
        return logger;
    }

    /** 시계. 보관 테스트가 실제로 기다리지 않게 주입할 수 있다. */
    public Clock clock() {
        return clock;
    }

    /**
     * 새 세대 ID(segment-format.md §8.1) 16바이트를 주는 곳. {@code null}이면 {@link java.security.SecureRandom}. 시험 고정본처럼
     * 바이트가 정해져야 하는 곳만 바꾼다 — 운영에서 바꾸면 세대가 겹쳐 멱등 키가 다시 부딪친다.
     */
    public java.util.function.Supplier<byte[]> generationSource() {
        return generationSource;
    }

    /**
     * 블록이 담을 수 있는 가장 큰 압축 전 payload. 목표 블록 크기이거나, 목표보다 큰 레코드가 혼자 블록을
     * 차지하는 경우다 (§4.3: 레코드를 쪼개지 않는다).
     */
    int maxBlockPayload() {
        return Math.max(blockBytes, maxRecordBytes + SegmentFormat.RECORD_FRAME_LEN);
    }

    StreamLayout layout() {
        return new StreamLayout(root, spillRoot(), stream);
    }

    @Override
    public String toString() {
        // 비밀 필드는 없지만 설정 객체 전체를 로그에 내지 않는다는 규칙(coding-rules §3.4)에 맞춰 요약만 준다.
        return "WriterConfig[stream=%s, mode=%s]".formatted(stream, mode);
    }

    /** {@link WriterConfig}를 만든다. 0이나 {@code null}인 값은 문서화된 기본값을 받는다. */
    public static final class Builder {
        private Path root;
        private Path spillRoot;
        private String stream;
        private Mode mode;
        private long segmentBytes;
        private int blockBytes;
        private int writeAlignBytes;
        private int compression = SegmentFormat.COMPRESSION_NONE;
        private int maxRecordBytes;
        private Duration commitInterval;
        private long commitBytes;
        private Duration pollInterval;
        private Duration minRetention;
        private Duration retentionInterval;
        private long primaryMaxBytes;
        private long spillMaxBytes;
        private double spillHighRatio;
        private double spillLowRatio;
        private List<String> requiredConsumers;
        private System.Logger logger;
        private Clock clock;
        private java.util.function.Supplier<byte[]> generationSource;

        private Builder() {}

        public Builder root(Path v) {
            root = v;
            return this;
        }

        public Builder spillRoot(Path v) {
            spillRoot = v;
            return this;
        }

        public Builder stream(String v) {
            stream = v;
            return this;
        }

        public Builder mode(Mode v) {
            mode = v;
            return this;
        }

        public Builder segmentBytes(long v) {
            segmentBytes = v;
            return this;
        }

        public Builder blockBytes(int v) {
            blockBytes = v;
            return this;
        }

        public Builder writeAlignBytes(int v) {
            writeAlignBytes = v;
            return this;
        }

        /** {@link SegmentFormat#COMPRESSION_NONE}(기본) 또는 {@link SegmentFormat#COMPRESSION_LZ4}. */
        public Builder compression(int v) {
            compression = v;
            return this;
        }

        public Builder maxRecordBytes(int v) {
            maxRecordBytes = v;
            return this;
        }

        public Builder commitInterval(Duration v) {
            commitInterval = v;
            return this;
        }

        public Builder commitBytes(long v) {
            commitBytes = v;
            return this;
        }

        public Builder pollInterval(Duration v) {
            pollInterval = v;
            return this;
        }

        public Builder minRetention(Duration v) {
            minRetention = v;
            return this;
        }

        public Builder retentionInterval(Duration v) {
            retentionInterval = v;
            return this;
        }

        public Builder primaryMaxBytes(long v) {
            primaryMaxBytes = v;
            return this;
        }

        public Builder spillMaxBytes(long v) {
            spillMaxBytes = v;
            return this;
        }

        public Builder spillHighRatio(double v) {
            spillHighRatio = v;
            return this;
        }

        public Builder spillLowRatio(double v) {
            spillLowRatio = v;
            return this;
        }

        /** 필수 소비자. {@code null}이면 스트림 기본값, 빈 목록이면 "필수 소비자 없음". */
        public Builder requiredConsumers(List<String> v) {
            requiredConsumers = v == null ? null : List.copyOf(v);
            return this;
        }

        public Builder logger(System.Logger v) {
            logger = v;
            return this;
        }

        /** 세대 ID 난수원(시험용). {@link WriterConfig#generationSource()}. */
        public Builder generationSource(java.util.function.Supplier<byte[]> v) {
            generationSource = v;
            return this;
        }

        public Builder clock(Clock v) {
            clock = v;
            return this;
        }

        /**
         * 기본값을 채우고 검증한다 (Go {@code Config.validate}와 같은 규칙·메시지).
         *
         * @throws IllegalArgumentException 설정이 잘못됐을 때. 메시지에 키 이름이 들어간다
         */
        public WriterConfig build() {
            WriterConfig c = new WriterConfig(this);
            c.validate();
            return c;
        }
    }

    private void validate() {
        if (root == null) {
            throw new IllegalArgumentException("journal: %s가 필요하다".formatted(KEY_ROOT));
        }
        JournalNames.validateStreamName(stream);
        switch (mode) {
            case PERFORMANCE -> {
                if (spillRoot == null) {
                    throw new IllegalArgumentException(
                            "journal: performance 모드에서는 %s가 필요하다".formatted(KEY_SPILL_ROOT));
                }
                if (spillRoot.toAbsolutePath().normalize().equals(root.toAbsolutePath().normalize())) {
                    // 같으면 spill이 자기 자신으로 복사하다 원본을 지운다.
                    throw new IllegalArgumentException(
                            "journal: %s와 %s는 달라야 한다".formatted(KEY_ROOT, KEY_SPILL_ROOT));
                }
            }
            case DURABLE -> {
                // spill 위치가 없다.
            }
        }
        if (blockBytes < SegmentFormat.MIN_BLOCK_BYTES || blockBytes > SegmentFormat.MAX_BLOCK_BYTES) {
            throw new IllegalArgumentException(
                    "journal: %s=%d는 %d과 %d 사이여야 한다 (docs/architecture.md §4.3)"
                            .formatted(KEY_BLOCK_BYTES, blockBytes, SegmentFormat.MIN_BLOCK_BYTES,
                                    SegmentFormat.MAX_BLOCK_BYTES));
        }
        if (!SegmentFormat.validWriteAlign(writeAlignBytes)) {
            throw new IllegalArgumentException(
                    "journal: %s=%d는 8의 배수인 2의 거듭제곱이어야 한다".formatted(KEY_WRITE_ALIGN_BYTES, writeAlignBytes));
        }
        if (maxRecordBytes < 1 || maxRecordBytes > SegmentFormat.DEFAULT_MAX_RECORD_BYTES) {
            throw new IllegalArgumentException(
                    "journal: %s=%d는 1과 %d 사이여야 한다 (segment-format.md §7)"
                            .formatted(KEY_MAX_RECORD_BYTES, maxRecordBytes, SegmentFormat.DEFAULT_MAX_RECORD_BYTES));
        }
        switch (compression) {
            case SegmentFormat.COMPRESSION_NONE, SegmentFormat.COMPRESSION_LZ4 -> {
                // 지원한다
            }
            case SegmentFormat.COMPRESSION_ZSTD ->
                    // Go와 같다: v0는 두 언어 모두 none·lz4만 한다. zstd를 쓰면 reader가 거부할 세그먼트가 생긴다.
                    throw new IllegalArgumentException(
                            "journal: %s=zstd는 v0에 구현되지 않았다. none 또는 lz4를 쓴다".formatted(KEY_COMPRESSION));
            default -> throw new IllegalArgumentException(
                    "journal: %s=%d는 모르는 값이다".formatted(KEY_COMPRESSION, compression));
        }
        // 세그먼트는 적어도 헤더 + 최악 크기 블록 하나 + 꼬리를 담아야 한다.
        long minSegment = SegmentFormat.SEGMENT_HEADER_LEN
                + SegmentFormat.align(SegmentFormat.BLOCK_HEADER_LEN + (long) maxBlockPayload(), writeAlignBytes)
                + SegmentFormat.SEGMENT_FOOTER_LEN;
        if (segmentBytes < minSegment) {
            throw new IllegalArgumentException(
                    "journal: %s=%d는 블록 하나를 담기에 작다. 최소 %d 필요"
                            .formatted(KEY_SEGMENT_BYTES, segmentBytes, minSegment));
        }
        if (commitInterval.isNegative() || retentionInterval.isNegative() || pollInterval.isNegative()
                || minRetention.isNegative()) {
            throw new IllegalArgumentException("journal: 기간 설정은 음수일 수 없다");
        }
        if (commitBytes < 0) {
            throw new IllegalArgumentException("journal: %s는 음수일 수 없다".formatted(KEY_COMMIT_BYTES));
        }
        // Go는 NaN을 비교로 못 걸러 통과시킨다. 여기서는 유한한 값만 받는다(더 엄격한 쪽이라 호환에 영향이 없다).
        if (!Double.isFinite(spillHighRatio) || spillHighRatio <= 0 || spillHighRatio > 1) {
            throw new IllegalArgumentException(
                    "journal: %s=%s는 (0, 1] 범위여야 한다".formatted(KEY_SPILL_HIGH_RATIO, spillHighRatio));
        }
        if (!Double.isFinite(spillLowRatio) || spillLowRatio <= 0 || spillLowRatio >= spillHighRatio) {
            throw new IllegalArgumentException(
                    "journal: %s=%s는 (0, %s=%s) 범위여야 한다"
                            .formatted(KEY_SPILL_LOW_RATIO, spillLowRatio, KEY_SPILL_HIGH_RATIO, spillHighRatio));
        }
        if (primaryMaxBytes < 0 || spillMaxBytes < 0) {
            throw new IllegalArgumentException(
                    "journal: %s·%s는 음수일 수 없다".formatted(KEY_PRIMARY_MAX_BYTES, KEY_SPILL_MAX_BYTES));
        }
        for (String name : requiredConsumers) {
            JournalNames.validateConsumerName(Objects.requireNonNull(name));
        }
    }
}
