build.sh가 schema/log-schema.json과 schema/dictionaries/를 여기에 복사해 바이너리에 넣는다(go:embed).
저장소에는 이 파일만 커밋한다. 복사본이 없으면 loggen은 상위 디렉터리에서 schema/를 찾거나 --schema를 쓴다.
