import { request } from '../request';

export interface WarehousePage<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface WarehouseLocation {
  locationId: string;
  code: string;
  name: string;
  version: number;
  frozen: boolean;
}

export interface MaterialSpecification {
  materialName: string;
  materialCode: string;
  material: string | null;
  grade: string | null;
  unit: string;
  widthMm: string | null;
  thicknessMm: string | null;
  widthToleranceMm: string | null;
  thicknessToleranceMm: string | null;
}

export interface RegisteredMaterial {
  specificationId: string;
  specification: MaterialSpecification;
  specificationKey: string;
  availableQuantity: string;
}

export type MaterialRequestStatus = 'PENDING_ISSUE' | 'PARTIALLY_ISSUED' | 'STOP_PENDING' | 'REMAINDER_CLOSED' | 'COMPLETED' | 'CANCELLED';
export type MaterialStopDecision = 'APPROVE' | 'REJECT';

export interface IssueStock {
  batchId: string;
  locationId: string;
  locationCode: string;
  locationName: string;
  availableQuantity: string;
  firstStockedAt: string;
}

export interface IssueAllocation {
  requestLineId: string;
  batchId: string;
  locationId: string;
  quantity: string;
}

export interface MaterialRequest {
  materialRequestId: string;
  number: string;
  department: string;
  purpose: string;
  productionOrderNo: string | null;
  status: MaterialRequestStatus;
  version: number;
  requestedByName: string;
  requestedAt: string;
}

export interface MaterialRequestLine {
  requestLineId: string;
  specificationId: string;
  specification: MaterialSpecification;
  requestedQuantity: string;
  issuedQuantity: string;
  returnedQuantity: string;
  netIssuedQuantity: string;
  pendingQuantity: string;
  closedQuantity: string;
}

export interface MaterialRequestDetail {
  request: MaterialRequest;
  lines: MaterialRequestLine[];
  history: Array<{ action: 'SUBMITTED' | 'CANCELLED' | 'ISSUED' | 'STOP_REQUESTED' | 'STOP_APPROVED' | 'STOP_REJECTED' | 'RETURNED'
    | 'CORRECTION_REQUESTED' | 'CORRECTION_APPROVED' | 'CORRECTION_REJECTED';
    actorName: string; reason: string | null; occurredAt: string }>;
  issues: PostedMaterialIssue[];
  canCancel: boolean;
}

export interface PostedMaterialIssue {
  issueId: string;
  number: string;
  actorName: string;
  occurredAt: string;
  reversed: boolean;
  corrections: IssueCorrection[];
  allocations: Array<IssueAllocation & { allocationId: string; movementId: string; locationCode: string;
    returnedQuantity: string; returnableQuantity: string; balanceAfter: string | null }>;
  returns: Array<{ returnId: string; number: string; actorName: string; occurredAt: string; reason: string;
    lines: Array<MaterialReturnInput & { returnLineId: string; originalMovementId: string; movementId: string;
      batchId: string; locationId: string; locationCode: string; unit: string }> }>;
}

export interface IssueCorrection {
  correctionId: string;
  status: 'PENDING' | 'APPROVED' | 'REJECTED';
  reason: string;
  requestedBy: string;
  requesterName: string;
  requestedAt: string;
  reviewReason: string | null;
  reviewerName: string | null;
  reviewedAt: string | null;
  movements: Array<MaterialReturnInput & { originalMovementId: string; movementId: string; batchId: string;
    locationId: string; locationCode: string; unit: string }>;
}

export interface MaterialReturnInput {
  issueAllocationId: string;
  quantity: string;
}

export interface MaterialRequestDraft {
  department: string;
  purpose: string;
  productionOrderNo: string;
  lines: Array<{ specificationId: string; quantity: string }>;
}

export interface PendingReceiptHeader {
  correctionPreparation: boolean;
  receiptId: string;
  sourceVersion: number;
  status: string;
  deliveryNo: string;
  contractNumber: string;
  contractStatus: string;
  supplierName: string;
  arrivedAt: string;
}

export interface PendingReceiptLine {
  contractLineId: string;
  specification: MaterialSpecification;
  acceptedQuantity: string;
  inboundQuantity: string;
  remainingQuantity: string;
}

export interface PendingReceipt {
  receipt: PendingReceiptHeader;
  lines: PendingReceiptLine[];
  correctionPreparation: boolean;
  blockedReason: string | null;
}

export interface WarehouseReceiptSource {
  receipt: PendingReceiptHeader;
  lines: Array<{
    contractLineId: string;
    specification: MaterialSpecification;
    weighedQuantity: string;
    acceptedQuantity: string;
    returnedQuantity: string;
  }>;
}

export interface InboundHeader {
  inboundId: string;
  receiptId: string;
  sourceVersion: number;
  status: 'DRAFT' | 'CONFIRMED' | 'REVERSED' | 'INVALIDATED';
  version: number;
  deliveryNo: string;
  contractNumber: string;
  note: string | null;
  createdBy: string;
  createdAt: string;
  confirmedBy: string | null;
  confirmerName: string | null;
  confirmedAt: string | null;
}

export interface InboundLineInput {
  contractLineId: string;
  locationId: string;
  quantity: string;
}

export interface InboundInput {
  receiptId: string;
  sourceVersion: number;
  requestId: string;
  note: string;
  lines: InboundLineInput[];
}

interface StockSource {
  batchId: string;
  receiptId: string | null;
  contractLineId: string | null;
  sourceVersion: number | null;
  deliveryNo: string | null;
  locationId: string;
  locationCode: string;
  locationName: string;
  specification: MaterialSpecification;
}

export interface StockSummary {
  specification: MaterialSpecification;
  specificationKey: string;
  onHandQuantity: string;
  availableQuantity: string;
  openingQuantity: string;
}

export interface StockDetail extends StockSource {
  correctionPreparation: boolean;
  inactiveSource: boolean;
  countId: string | null;
  countNumber: string | null;
  openingId: string | null;
  sourceNote: string | null;
  onHandQuantity: string;
  availableQuantity: string;
  locationFrozen: boolean;
}

export interface StockMovement extends StockSource {
  movementId: string;
  sourceType: string;
  sourceId: string;
  quantity: string;
  balanceAfter: string;
  actorId: string;
  actorName: string;
  occurredAt: string;
  countNumber: string | null;
  originCountId: string | null;
  originCountNumber: string | null;
  openingId: string | null;
  sourceNote: string | null;
  reason: string | null;
}

export type OpeningDraft = {
  locationId: string;
  quantity: string;
  sourceNote: string;
} & ({ specification: MaterialSpecification } | { specificationId: string });

export interface OpeningStock {
  openingId: string;
  status: 'DRAFT' | 'CONFIRMED';
  version: number;
  batchId: string | null;
  specification: MaterialSpecification;
  locationId: string;
  locationCode: string;
  locationName: string;
  locationFrozen: boolean;
  quantity: string;
  sourceNote: string;
  createdByName: string;
  createdAt: string;
  confirmedByName: string | null;
  confirmedAt: string | null;
}

export interface OpeningDetail {
  opening: OpeningStock;
  movements: StockMovement[];
}

export interface TransferInput {
  batchId: string;
  fromLocationId: string;
  toLocationId: string;
  quantity: string;
  note: string;
  requestId: string;
}

export interface TransferDetail extends Omit<TransferInput, 'requestId' | 'note'> {
  transferId: string;
  note: string | null;
  actorId: string;
  actorName: string;
  occurredAt: string;
  targetBalance: string;
  movements: StockMovement[];
}

export interface InboundDetail {
  correctionPreparation: boolean;
  inbound: InboundHeader;
  lines: Array<InboundLineInput & { locationCode: string; materialName: string }>;
  movements: StockMovement[];
  receiptLines: PendingReceiptLine[];
  reversal: { reason: string; actorId: string; actorName: string; occurredAt: string } | null;
}

export type CountStatus = 'COUNTING' | 'PENDING_REVIEW' | 'COMPLETED' | 'APPROVED' | 'REJECTED' | 'CANCELLED';
export type CountDecision = 'APPROVE' | 'REJECT';

export interface CountHeader {
  countId: string;
  number: string;
  locationId: string;
  locationCode: string;
  locationName: string;
  locationFrozen: boolean;
  status: CountStatus;
  version: number;
  note: string | null;
  startedBy: string;
  startedByName: string;
  startedAt: string;
  finishedBy: string | null;
  finishedByName: string | null;
  finishedAt: string | null;
  cancelReason: string | null;
  submittedBy: string | null;
  submittedByName: string | null;
  submittedAt: string | null;
  lineCount: number;
  recordedCount: number;
}

export interface CountLineInput {
  countLineId: string;
  actualQuantity: string | null;
  reason: string | null;
}

export interface CountLine extends CountLineInput {
  batchId: string;
  deliveryNo: string | null;
  originCountNumber: string | null;
  specification: MaterialSpecification;
  bookQuantity: string;
}

export interface PendingReceiptNoteInput {
  receiptId: string;
  contractLineId: string;
  quantity: string;
  note: string;
}

export interface PendingReceiptNote extends PendingReceiptNoteInput {
  deliveryNo: string;
  materialName: string;
  unit: string;
}

export interface CountExtraInput {
  specification: MaterialSpecification;
  specificationId?: string;
  actualQuantity: string;
  reason: string;
}

type CountExtraPayload = Pick<CountExtraInput, 'actualQuantity' | 'reason'> &
  ({ specification: MaterialSpecification } | { specificationId: string });

export interface CountExtraLine extends CountExtraInput {
  extraLineId: string;
  batchId: string | null;
}

export interface CountReview {
  reviewerId: string;
  reviewerName: string;
  decision: CountDecision;
  reason: string | null;
  reviewedAt: string;
}

export interface CountDetail {
  count: CountHeader;
  lines: CountLine[];
  pendingReceiptNotes: PendingReceiptNote[];
  extraLines: CountExtraLine[];
  review: CountReview | null;
  adjustments: StockMovement[];
}

interface PageParams {
  page: number;
  size: number;
}

interface StockParams extends PageParams {
  materialCode?: string;
  locationId?: string;
  deliveryNo?: string;
  specificationKey?: string;
}

const prefix = '/warehouse';
const inbounds = prefix + '/inbounds';
const locations = prefix + '/locations';
const pending = prefix + '/pending-receipts';
const counts = prefix + '/counts';
const transfers = prefix + '/transfers';
const openings = prefix + '/opening-stocks';
const materialRequests = prefix + '/material-requests';

export function fetchWarehouseLocations(signal?: AbortSignal) {
  return request<WarehouseLocation[]>({ url: locations, signal });
}
export function createLocation(data: { code: string; name: string; requestId: string }) {
  return request<WarehouseLocation>({ url: locations, method: 'post', data });
}
export function renameLocation(id: string, data: { name: string; version: number; requestId: string }) {
  return request<WarehouseLocation>({ url: locations + '/' + id, method: 'put', data });
}
export function fetchPendingReceipts(params: PageParams & {
  deliveryNo?: string; contractNumber?: string; materialCode?: string;
}, signal: AbortSignal) {
  return request<WarehousePage<PendingReceiptHeader>>({ url: pending, params, signal });
}
export function fetchPendingReceipt(id: string, signal?: AbortSignal) {
  return request<PendingReceipt>({ url: pending + '/' + id, signal });
}
export function fetchInbounds(params: PageParams & { deliveryNo?: string }, signal: AbortSignal) {
  return request<WarehousePage<InboundHeader>>({ url: inbounds, params, signal });
}
export function fetchInbound(id: string, signal?: AbortSignal) {
  return request<InboundDetail>({ url: inbounds + '/' + id, signal });
}
export function createInbound(data: InboundInput) {
  return request<InboundDetail>({ url: inbounds, method: 'post', data });
}
export function updateInbound(id: string, data: InboundInput & { version: number }) {
  return request<InboundDetail>({ url: inbounds + '/' + id, method: 'put', data });
}
export function confirmInbound(id: string, data: { version: number; requestId: string }) {
  return request<InboundDetail>({ url: inbounds + '/' + id + '/confirm', method: 'post', data });
}

export function reverseInbound(id: string, data: { version: number; requestId: string; reason: string }) {
  return request<InboundDetail>({ url: inbounds + '/' + id + '/reverse', method: 'post', data });
}
export function fetchReceiptInbounds(id: string, params: PageParams, signal: AbortSignal) {
  return request<WarehousePage<InboundDetail>>({ url: prefix + '/receipts/' + id + '/inbounds', params, signal });
}
export function fetchWarehouseReceipt(id: string, signal: AbortSignal, sourceVersion?: number | null) {
  return request<WarehouseReceiptSource>({ url: prefix + '/receipts/' + id, signal, params: { sourceVersion: sourceVersion ?? undefined } });
}
export function fetchStockSummary(params: StockParams, signal: AbortSignal) {
  return request<WarehousePage<StockSummary>>({ url: prefix + '/stocks/summary', params, signal });
}
export function fetchStockDetails(params: StockParams & { batchId?: string }, signal: AbortSignal) {
  return request<WarehousePage<StockDetail>>({ url: prefix + '/stocks/details', params, signal });
}
export function fetchStockMovements(params: PageParams & { batchId: string; locationId: string; sourceId?: string }, signal: AbortSignal) {
  return request<WarehousePage<StockMovement>>({ url: prefix + '/stock-movements', params, signal });
}

export function createTransfer(data: TransferInput) {
  return request<TransferDetail>({ url: transfers, method: 'post', data });
}

export function fetchTransfer(id: string, signal: AbortSignal) {
  return request<TransferDetail>({ url: transfers + '/' + id, signal });
}

export function fetchOpeningStocks(params: PageParams, signal: AbortSignal) {
  return request<WarehousePage<OpeningStock> & { acceptingOpeningStock: boolean }>({ url: openings, params, signal });
}

export function fetchOpeningStock(id: string, signal: AbortSignal) {
  return request<OpeningDetail>({ url: openings + '/' + id, signal });
}

export function createOpeningStock(data: OpeningDraft & { requestId: string }) {
  return request<OpeningDetail>({ url: openings, method: 'post', data });
}

export function confirmOpeningStock(id: string, data: { version: number; requestId: string }) {
  return request<OpeningDetail>({ url: openings + '/' + id + '/confirm', method: 'post', data });
}

export function fetchCounts(params: PageParams & { locationId?: string; status?: CountStatus }, signal: AbortSignal) {
  return request<WarehousePage<CountHeader>>({ url: counts, params, signal });
}

export function fetchCount(id: string, signal: AbortSignal) {
  return request<CountDetail>({ url: counts + '/' + id, signal });
}

export function startCount(data: { locationId: string; note: string; requestId: string }) {
  return request<CountDetail>({ url: counts, method: 'post', data });
}

export function saveCount(id: string, data: {
  version: number; requestId: string; countedLines: CountLineInput[]; pendingReceiptNotes?: PendingReceiptNoteInput[];
  extraLines?: CountExtraPayload[];
}) {
  return request<CountDetail>({ url: counts + '/' + id, method: 'put', data });
}

export function submitCount(id: string, data: { version: number; requestId: string }) {
  return request<CountDetail>({ url: counts + '/' + id + '/submit', method: 'post', data });
}

export function cancelCount(id: string, data: { version: number; requestId: string; reason: string }) {
  return request<CountDetail>({ url: counts + '/' + id + '/cancel', method: 'post', data });
}

export function reviewCount(id: string, data: { version: number; requestId: string; decision: CountDecision; reason: string }) {
  return request<CountDetail>({ url: counts + '/' + id + '/review', method: 'post', data });
}

export function fetchRegisteredSpecifications(keyword: string, signal: AbortSignal) {
  return fetchRequestStock({ keyword, size: 20, page: 1 }, signal);
}

export function fetchRequestStock(params: PageParams & { keyword?: string }, signal: AbortSignal) {
  return request<WarehousePage<RegisteredMaterial>>({ url: prefix + '/material-specs', params, signal });
}

export function fetchRequestDepartments() {
  return request<{ departments: string[]; canSubmit: boolean }>({ url: materialRequests + '/departments' });
}

export function fetchMaterialRequests(params: PageParams & { keyword?: string; department?: string; status?: MaterialRequestStatus;
  pendingCorrection?: boolean }, signal: AbortSignal) {
  return request<WarehousePage<MaterialRequest>>({ url: materialRequests, params, signal });
}

export function fetchMaterialRequest(id: string, signal: AbortSignal) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/' + id, signal });
}

export function submitMaterialRequest(data: MaterialRequestDraft & { requestId: string }) {
  return request<MaterialRequestDetail>({ url: materialRequests, method: 'post', data });
}

export function cancelMaterialRequest(id: string, data: { version: number; reason: string; requestId: string }) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/' + id + '/cancel', method: 'post', data });
}

export function stopMaterialRequest(id: string, data: { version: number; reason: string; requestId: string }) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/' + id + '/stop', method: 'post', data });
}

export function reviewMaterialStop(id: string, data: { version: number; reason: string; requestId: string; decision: MaterialStopDecision }) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/' + id + '/stop/review', method: 'post', data });
}

export function fetchIssueStock(id: string, params: PageParams & { requestLineId: string }, signal: AbortSignal) {
  return request<WarehousePage<IssueStock>>({ url: materialRequests + '/' + id + '/issue-stock', params, signal });
}

export function confirmMaterialIssue(id: string, data: { version: number; requestId: string; allocations: IssueAllocation[] }) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/' + id + '/issues', method: 'post', data });
}

export function fetchMaterialRequestByIssue(id: string, signal: AbortSignal) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/issue/' + id, signal });
}

export function fetchMaterialRequestByReturn(id: string, signal: AbortSignal) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/return/' + id, signal });
}

export function fetchMaterialRequestByCorrection(id: string, signal: AbortSignal) {
  return request<MaterialRequestDetail>({ url: materialRequests + '/correction/' + id, signal });
}

type CorrectionCommand = { version: number; requestId: string; reason: string };

export function requestIssueCorrection(issueId: string, data: CorrectionCommand) {
  return request<MaterialRequestDetail>({ url: prefix + '/issues/' + issueId + '/corrections', method: 'post', data });
}

export function reviewIssueCorrection(issueId: string, correctionId: string, data: CorrectionCommand & { decision: 'APPROVE' | 'REJECT' }) {
  return request<MaterialRequestDetail>({ url: prefix + '/issues/' + issueId + '/corrections/' + correctionId + '/review', method: 'post', data });
}

export function registerMaterialReturn(issueId: string, data: { version: number; requestId: string; reason: string; lines: MaterialReturnInput[] }) {
  return request<MaterialRequestDetail>({ url: prefix + '/issues/' + issueId + '/returns', method: 'post', data });
}
