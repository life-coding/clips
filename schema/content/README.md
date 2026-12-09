# schema/content — 보안 콘텐츠 팩 (위젯·화면·상수)

장비별 화면 지식(Dashboard·Monitor·Analysis 위젯과 화면 배치)을 **코드가 아니라 이 디렉터리의 파일**로 둔다
(docs/spec/security-content.md SC-D1, ADR-0009). 엔진·server·화면에는 장비 유형 분기가 없다.

| 파일 | 형식 | 누가 |
|---|---|---|
| `constants.json` | [spec/content/constants.schema.json](../../spec/content/constants.schema.json) | A13 |
| `widgets/<id>.json` | [spec/content/widget.schema.json](../../spec/content/widget.schema.json) | A13 |
| `boards/<id>.json` | [spec/content/board.schema.json](../../spec/content/board.schema.json) | A13 |

- 형식·뜻·조립 규칙·검사 규칙(V0~V11)은 [spec/content/README.md](../../spec/content/README.md)가 원본이다. 예제는 `spec/content/examples/`.
- 검사: 모양은 `go test ./spec/verify/...`(`TestContentFilesValidate`), 뜻은 생성기 `ContentPack`(`./gradlew :schema:generator:generate`·`build`).
- 이 디렉터리가 있으면 생성기가 검사를 돌린다. 파일이 하나도 없으면 검사할 것이 없어 통과한다(S6 시점).
