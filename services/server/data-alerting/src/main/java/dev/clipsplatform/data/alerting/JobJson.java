package dev.clipsplatform.data.alerting;

// 작업 하나를 jobs.yaml `Job` 모양으로 (미리보기 202 응답 — alerting.yaml previewAlertRule, 작업 H33).
//
// 작업 API(GET /api/v1/jobs/{id})의 직렬화는 app-visibility-search(ExportEndpoints)에 있다. data 계층은 app을 볼 수 없어(ADR-0001)
// 같은 모양을 여기 한 번 더 쓴다 — 세 번째 쓰임이 생기면 platform-job으로 올린다(docs/coding-rules.md §2.8).

import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobProgress;

/** 작업 직렬화. 상태가 없다. */
final class JobJson {

    private JobJson() {
    }

    /** jobs.yaml Job. 막 만든 작업만 싣는다 — 결과는 작업 API가 준다. */
    static JsonObject of(Job job) {
        JsonObject.Builder json = JsonObject.builder()
                .put("id", job.id())
                .put("kind", job.kind())
                .put("state", job.state().wire())
                .put("created_at", job.createdAt().toString())
                .put("created_by", job.createdBy())
                // 아직 집어 가지 않은 작업은 0번째 시도다. 계약은 1부터(jobs.yaml attempt.minimum).
                .put("attempt", Math.max(1, job.attempt()));
        job.startedAt().ifPresent(at -> json.put("started_at", at.toString()));
        job.finishedAt().ifPresent(at -> json.put("finished_at", at.toString()));
        job.progress().ifPresent(progress -> json.put("progress", progress(progress)));
        job.error().ifPresent(error -> json.put("error", JsonObject.builder().put("code", error.code())
                .put("message", error.message()).build()));
        return json.build();
    }

    private static JsonObject progress(JobProgress progress) {
        JsonObject.Builder json = JsonObject.builder().put("done", progress.done()).put("unit", progress.unit().wire());
        progress.total().ifPresent(total -> json.put("total", total));
        return json.build();
    }
}
