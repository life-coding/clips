import { useQuery } from "@tanstack/react-query";

/** P0: 백엔드 헬스체크 연결 확인용 최소 화면. P1에서 보고서 뷰어로 확장. */
export function App() {
  const { data, isLoading, isError } = useQuery({
    queryKey: ["health"],
    queryFn: async () => {
      const res = await fetch("/health");
      if (!res.ok) throw new Error("health check failed");
      return res.json() as Promise<{ status: string; env: string }>;
    },
  });

  return (
    <main style={{ fontFamily: "system-ui, sans-serif", padding: 40 }}>
      <h1>Clips — AI 브리핑 비서</h1>
      <p>주제를 등록하면 자동으로 수집·요약해 보고서를 만들어 드립니다.</p>
      <hr />
      <h3>백엔드 연결 상태</h3>
      {isLoading && <p>확인 중…</p>}
      {isError && <p style={{ color: "crimson" }}>백엔드에 연결할 수 없습니다 (make api 실행 필요)</p>}
      {data && (
        <p style={{ color: "green" }}>
          연결됨 · status=<b>{data.status}</b> · env=<b>{data.env}</b>
        </p>
      )}
    </main>
  );
}
