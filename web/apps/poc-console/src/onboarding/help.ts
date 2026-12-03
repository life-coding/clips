/**
 * 로그 유형 등록 화면의 도움말 문구 (docs/ui/log-onboarding.md §3.0).
 *
 * 설명은 본문에 문단으로 늘어놓지 않는다. 설명이 필요한 요소만 여기 키를 갖고, 화면은 도움말 아이콘(ⓘ)으로만 연다.
 * 키가 없는 요소에는 아이콘을 두지 않는다. 공용 HelpTip(J6)이 들어오면 `HelpIcon`만 바꾼다.
 */
export const HELP = {
  candidates: '식별 규칙에 맞지 않은 로그를 리스너·형식·헤더 패턴으로 묶은 것. 원본은 저장하지 않고 건수만 센다.',
  unmatchedCount: '카운터 시작(server 기동) 뒤 센 건수. 원본은 이 화면이 열려 있는 동안 들어온 것만 보인다.',
  liveRaw: '원본은 저장하지 않는다. 화면을 떠나면 사라진다. 매핑에 쓸 원본은 "샘플로 고르기"로 초안에 함께 저장한다.',
  suppressed: '스트림 송출 상한(초당 200건)을 넘어 건너뛴 원본 수. 카운터는 정확하다.',
  selectedSamples: '초안과 함께 저장되는 유일한 원본. 최대 20건·64 KiB. 미리보기와 재검증에 쓴다.',
  eventClass: 'OCSF class와 activity. type_uid = class_uid × 100 + activity_id.',
  source: 'OCSF metadata.product(vendor_name·name), metadata.log_name, metadata.event_code로 나간다.',
  identification: '모든 조건이 맞으면(AND) 이 로그 유형으로 본다. 정규식은 쓰지 않는다.',
  confidence: '제안의 확신도. 낮음은 이름 단서 없이 값 모양만 맞았거나 대상이 없다는 뜻이다.',
  disposition: '매핑: OCSF 속성 / 승격: 장비 고유 필드(dev.*) / unmapped: OCSF unmapped 객체 / 버림: 저장 안 함(원본에는 남음)',
  mappedRatio: '식별된 건의 원본 필드 중 저장 컬럼(매핑·승격)이 된 비율.',
  apply: '적용은 비동기다. 대기 → 적용됨/실패. 실패하면 앞 활성 버전이 계속 쓰인다.',
  builtinNoSamples: '기본 콘텐츠는 초안 샘플이 없다. 미리보기는 샘플을 고른 초안에서만 된다.',
} as const;

export type HelpKey = keyof typeof HELP;
