package dev.clipsplatform.data.ingestconfig;

// 처음 보는 로그 종류 후보와 그 후보로 만든 로그 유형의 연결 (log-onboarding.yaml Candidate.status·log_type_id).

import java.util.OptionalLong;

/**
 * 후보 하나의 연결. 불변이다.
 *
 * @param logTypeId 후보로 만든 로그 유형
 * @param registered 그 로그 유형에 활성판이 있다({@code registered}). 없으면 초안만 있다({@code drafting})
 * @param activationRevision 활성화로 오른 설정 리비전. 재처리는 ingest가 이 리비전 이상을 적용한 뒤에 시작한다(IC-R18)
 */
public record CandidateLink(String logTypeId, boolean registered, OptionalLong activationRevision) {
}
