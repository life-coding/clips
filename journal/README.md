# journal

로컬 append-only Journal (docs/architecture.md §4.3). 형식은 `spec/journal`을 따른다.

| 경로 | 내용 |
|---|---|
| `go/` | writer·reader (Go) |
| `java/` | reader (Java). store-lucene, realtime 등 Java 소비자용 |
