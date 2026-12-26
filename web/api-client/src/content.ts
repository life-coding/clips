/**
 * 보안 콘텐츠 API (spec/openapi/content.yaml, S6) — 화면(보드) 목록과 펼친 화면 하나.
 *
 * 타입은 생성물에서 온다. 위젯의 그리는 법(`viz`)은 content.yaml이 spec/content/widget.schema.json에 맡겨 OpenAPI 생성물에서는
 * 열린 객체라서, 같은 JSON Schema에서 따로 만든 `content-viz.ts`의 `Viz`로 좁힌다(`readViz`).
 * 위젯 데이터는 이 API가 아니라 각 실행 API(`stats/query`·`logs/search`·`devices/status`)를 화면이 직접 부른다(SC-D6).
 */
import { getJson, query, type RequestOptions } from './http.js';
import type { components } from './generated/content.js';
import type { components as VizComponents } from './generated/content-viz.js';

type Schemas = components['schemas'];

export type ContentBoardList = Schemas['BoardListResponse'];
export type ContentBoardSummary = Schemas['BoardSummary'];
export type ContentBoard = Schemas['Board'];
export type ContentWidget = Schemas['Widget'];
export type ContentWidgetSource = Schemas['WidgetSource'];
export type ContentStatsSource = Schemas['StatsWidgetSource'];
export type ContentSearchSource = Schemas['SearchWidgetSource'];
export type ContentDeviceStatusSource = Schemas['DeviceStatusWidgetSource'];
/** 알람 원천(CC1, spec/content/README.md §4.35) — `queries`마다 `GET /api/v1/alerts` 하나. */
export type ContentAlertsSource = Schemas['AlertsWidgetSource'];
/** 기간 알람 요약 원천(FX12, spec/content/README.md §4.36) — `GET /api/v1/alerts/summary` 하나(비교면 둘). */
export type ContentAlertSummarySource = Schemas['AlertSummaryWidgetSource'];
export type ContentDrilldown = Schemas['WidgetDrilldown'];
export type ContentLayoutItem = Schemas['LayoutItem'];
export type ContentBoardParam = Schemas['BoardParam'];
export type ContentMenuSection = Schemas['MenuSection'];
export type ContentMenu = Schemas['Menu'];
export type ContentDeviceTypeRef = Schemas['DeviceTypeRef'];
export type ContentAvailability = Schemas['WidgetAvailability'];
/** S11-IA: 화면 모양·보기·알약 필드·누르기·개체 사전. 모두 선택 칸이라 S11-IA 이전 server 응답에는 없다. */
export type ContentPresentation = Schemas['Presentation'];
export type ContentBoardView = Schemas['BoardView'];
export type ContentViewBadge = Schemas['ViewBadge'];
export type ContentFilterField = Schemas['FilterField'];
export type ContentInteraction = Schemas['WidgetInteraction'];
export type ContentAction = Schemas['WidgetAction'];
export type ContentActionKind = ContentAction['kind'];
export type ContentEntity = Schemas['Entity'];
export type ContentEntityList = Schemas['EntityListResponse'];

export type Viz = VizComponents['schemas']['Viz'];
export type VizKind = Viz['kind'];
export type StatViz = VizComponents['schemas']['StatViz'];
export type LineViz = VizComponents['schemas']['LineViz'];
export type StackedBarViz = VizComponents['schemas']['StackedBarViz'];
export type MirrorAreaViz = VizComponents['schemas']['MirrorAreaViz'];
export type GanttViz = VizComponents['schemas']['GanttViz'];
export type TopTableViz = VizComponents['schemas']['TopTableViz'];
export type MatrixViz = VizComponents['schemas']['MatrixViz'];
export type BarViz = VizComponents['schemas']['BarViz'];
export type ListViz = VizComponents['schemas']['ListViz'];
export type VizMeasure = VizComponents['schemas']['Measure'];
export type VizTableColumn = VizComponents['schemas']['TableColumn'];
export type VizRowFilter = VizComponents['schemas']['RowFilter'];
export type VizUnit = VizComponents['schemas']['Unit'];
/** S11 그림(J15, spec/content/README.md §4.21~§4.28). */
export type HeatmapWeekViz = VizComponents['schemas']['HeatmapWeekViz'];
export type ChainViz = VizComponents['schemas']['ChainViz'];
export type ChainStage = VizComponents['schemas']['ChainStage'];
export type PhaseCompareViz = VizComponents['schemas']['PhaseCompareViz'];
export type PhaseRow = VizComponents['schemas']['PhaseRow'];
export type LayersViz = VizComponents['schemas']['LayersViz'];
export type VizLayer = VizComponents['schemas']['Layer'];
export type VizShade = VizComponents['schemas']['Shade'];
export type VizBaseline = VizComponents['schemas']['Baseline'];
export type DeltaPolarity = VizComponents['schemas']['DeltaPolarity'];
export type VizRowConditions = VizComponents['schemas']['RowConditions'];
export type VizRowTrend = VizComponents['schemas']['RowTrend'];
export type VizScore = VizComponents['schemas']['Score'];
export type VizScoreFactor = VizComponents['schemas']['ScoreFactor'];
export type VizDeriveTerm = VizComponents['schemas']['DeriveTerm'];
export type ContentWidgetInput = Schemas['WidgetInput'];
/** S12 그림(J19, spec/content/README.md §4.29~§4.32). */
export type EventStripViz = VizComponents['schemas']['EventStripViz'];
export type VizTags = VizComponents['schemas']['Tags'];
export type ContentWidgetDeviceTypes = Schemas['WidgetDeviceTypes'];

/** 이 콘솔이 그릴 줄 아는 부품(spec/content/README.md §4.8). 목록 밖은 "그릴 수 없는 위젯" 자리만 그린다(§8). */
export const KNOWN_VIZ_KINDS: readonly VizKind[] = [
  'stat',
  'line',
  'stacked_bar',
  'mirror_area',
  'gantt',
  'top_table',
  'matrix',
  'bar',
  'list',
  'heatmap_week',
  'chain',
  'phase_compare',
  'layers',
  'event_strip',
];

/**
 * 서버가 준 `viz`(열린 객체)를 부품 타입으로 좁힌다. `kind`가 이 콘솔이 아는 값이 아니면 `null` — 새 부품이 콘솔보다 먼저
 * 배포된 경우다(README §8). 나머지 칸은 server가 콘텐츠 스키마로 검사한 값이라 다시 검사하지 않는다(그리는 쪽이 칸마다
 * 없을 때를 견딘다).
 */
export function readViz(raw: Record<string, unknown>): Viz | null {
  const kind = raw['kind'];
  if (typeof kind !== 'string' || !(KNOWN_VIZ_KINDS as readonly string[]).includes(kind)) return null;
  return raw as unknown as Viz;
}

/** content.yaml `ContentId` 규칙. 경로 조각이라 맞지 않으면 보내지 않는다. */
const CONTENT_ID = /^[a-z][a-z0-9_]{0,31}(\.[a-z][a-z0-9_]{0,47}){1,3}$/;

export function isContentId(value: string): boolean {
  return value.length <= 128 && CONTENT_ID.test(value);
}

/**
 * 화면 목록(메뉴 만들기). `menu`를 주면 그 구역의 메뉴 화면만, 없으면 드릴다운 전용 화면까지 전부다.
 * 정렬은 server가 정한다(section → order → id, 메뉴 없는 화면은 맨 뒤).
 *
 * @throws ApiError 서버 오류.
 */
export function listContentBoards(
  menu?: ContentMenuSection,
  options?: RequestOptions,
): Promise<ContentBoardList> {
  return getJson(`/api/v1/content/boards${query({ menu })}`, options);
}

/**
 * 화면 하나 — 배치와 펼친 위젯 정의. `enabled: false`여도 `200`이다(장비 등록 안내를 그리려고).
 *
 * @throws ApiError 모르는 id면 `404`. id가 규칙에 맞지 않으면 보내지 않고 거절한다.
 */
export function getContentBoard(boardId: string, options?: RequestOptions): Promise<ContentBoard> {
  if (!isContentId(boardId)) {
    return Promise.reject(new Error(`화면 id가 명세 규칙에 맞지 않는다: ${boardId.slice(0, 128)}`));
  }
  return getJson(`/api/v1/content/boards/${boardId}`, options);
}

/**
 * 개체 사전(S11-IA, README §4.19) — Analysis › 조사의 종류 고르개와 주소 `peek`을 다시 열 때 쓴다.
 *
 * @throws ApiError 서버 오류. S11-IA 이전 server는 `404`다(화면은 화면 목록에서 개체를 짐작한다).
 */
export function listContentEntities(options?: RequestOptions): Promise<ContentEntityList> {
  return getJson('/api/v1/content/entities', options);
}
