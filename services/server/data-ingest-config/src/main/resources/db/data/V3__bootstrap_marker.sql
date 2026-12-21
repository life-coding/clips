-- 첫 기동 부트스트랩 표시 (작업 H26 결정 2, docs/spec/ingest-config.md IC-D10).
-- 씨앗과 기본 리스너는 "처음 한 번"만 넣는다. 리스너 표가 비었는지로 보면 관리자가 리스너를 다 지운 상태와 첫 기동을
-- 가를 수 없어 지운 기본 리스너가 재기동마다 되살아난다. 그래서 부트스트랩을 마친 시각을 머리 행에 남긴다.
ALTER TABLE data.config_revision_head ADD COLUMN bootstrapped_at timestamptz;

-- 이미 쓰던 DB(H26 전에 첫 기동을 마쳤다): 리비전을 한 번이라도 올렸으면 그때 씨앗 단계를 지났다. 표시를 채워
-- 올려 받은 설치에 기본 리스너가 갑자기 생기지 않게 한다(관리자가 일부러 지웠을 수 있다).
UPDATE data.config_revision_head SET bootstrapped_at = updated_at WHERE revision > 0;
