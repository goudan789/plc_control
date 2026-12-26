import { request } from '../request';

export interface SupplierInput {
  code: string;
  name: string;
  type: string;
  creditGrade: string;
  contactName: string;
  phone: string;
  address: string;
  note: string;
}

export interface Supplier extends Omit<SupplierInput, 'creditGrade' | 'contactName' | 'phone' | 'address' | 'note'> {
  supplierId: string;
  creditGrade: string | null;
  contactName: string | null;
  phone: string | null;
  address: string | null;
  note: string | null;
  active: boolean;
  version: number;
}

export interface SupplierFilters {
  keyword?: string;
  type?: string;
  active?: boolean;
}

interface SupplierPage {
  items: Supplier[];
  page: number;
  size: number;
  total: number;
}

const suppliersUrl = '/purchase/suppliers';

export function fetchSuppliers(params: SupplierFilters & { page: number; size: number }, signal: AbortSignal) {
  return request<SupplierPage>({ url: suppliersUrl, params, signal });
}

export function createSupplier(data: SupplierInput) {
  return request<Supplier>({ url: suppliersUrl, method: 'post', data });
}

export function updateSupplier(id: string, data: SupplierInput & { active: boolean; version: number }) {
  return request<Supplier>({ url: `${suppliersUrl}/${encodeURIComponent(id)}`, method: 'put', data });
}

export type PurchasePlanStatus = 'DRAFT' | 'PENDING_REVIEW' | 'APPROVED' | 'REJECTED';
export type PurchasePlanDecision = 'APPROVE' | 'REJECT';

export interface PurchasePlanLineInput {
  planLineId?: string;
  materialCode: string;
  materialName: string;
  unit: string;
  quantity: string;
  material?: string | null;
  grade?: string | null;
  widthMm?: string | null;
  thicknessMm?: string | null;
  widthToleranceMm?: string | null;
  thicknessToleranceMm?: string | null;
}

export interface PurchasePlanDraft {
  department: string;
  purpose: string;
  neededOn: string;
  lines: PurchasePlanLineInput[];
}

export interface PurchasePlanLine extends PurchasePlanLineInput {
  planLineId: string;
}

export interface PurchasePlanHeader extends Omit<PurchasePlanDraft, 'lines'> {
  planId: string;
  number: string;
  status: PurchasePlanStatus;
  version: number;
}

interface PurchasePlanSnapshot {
  plan: PurchasePlanHeader;
  lines: PurchasePlanLine[];
}

export interface PlanSubmission {
  requestId: string;
  submittedBy: string;
  submittedByName: string | null;
  submittedAt: string;
  snapshot: PurchasePlanSnapshot;
}

export interface PlanReview {
  submittedVersion: number;
  resultVersion: number;
  requestId: string;
  reviewedBy: string;
  reviewedByName: string | null;
  reviewedAt: string;
  decision: PurchasePlanDecision;
  reason: string | null;
}

export interface PurchasePlanDetail extends PurchasePlanHeader {
  lines: PurchasePlanLine[];
  submissions: PlanSubmission[];
  reviews: PlanReview[];
  approvedSnapshot: PurchasePlanSnapshot | null;
  lineCommitments: PlanCommitment[];
}

export interface PlanCommitment {
  planLineId: string;
  demandQuantity: string;
  signedQuantity: string;
  availableQuantity: string;
  acceptedQuantity: string;
  signedOutstandingQuantity: string;
  contracts: {
    planLineId: string;
    contractId: string;
    contractLineId: string;
    contractNumber: string;
    supplierName: string;
    status: PurchaseContractStatus;
    quantity: string;
  }[];
}

export interface PurchasePlanFilters {
  keyword?: string;
  status?: PurchasePlanStatus;
  department?: string;
}

const plansUrl = '/purchase/plans';
const planUrl = (id: string) => `${plansUrl}/${encodeURIComponent(id)}`;

export function fetchPurchasePlans(params: PurchasePlanFilters & { page: number; size: number }, signal: AbortSignal) {
  return request<{ items: PurchasePlanHeader[]; page: number; size: number; total: number }>({ url: plansUrl, params, signal });
}

export function fetchPurchasePlan(id: string, signal: AbortSignal) {
  return request<PurchasePlanDetail>({ url: planUrl(id), signal });
}

export function createPurchasePlan(data: PurchasePlanDraft) {
  return request<PurchasePlanDetail>({ url: plansUrl, method: 'post', data });
}

export function updatePurchasePlan(id: string, data: PurchasePlanDraft & { version: number }) {
  return request<PurchasePlanDetail>({ url: planUrl(id), method: 'put', data });
}

export function submitPurchasePlan(id: string, data: { version: number; requestId: string }) {
  return request<PurchasePlanDetail>({ url: `${planUrl(id)}/submit`, method: 'post', data });
}

export function reviewPurchasePlan(id: string, data: {
  version: number; requestId: string; decision: PurchasePlanDecision; reason?: string;
}) {
  return request<PurchasePlanDetail>({ url: `${planUrl(id)}/review`, method: 'post', data });
}

export type PurchaseContractStatus = 'DRAFT' | 'ACTIVE' | 'CLOSED';

export interface ContractAllocationInput {
  planLineId: string;
  quantity: string;
  coilCount?: number;
}

export interface ContractLineInput {
  contractLineId?: string;
  quantity: string;
  allocations: ContractAllocationInput[];
}

export interface ContractDraftInput {
  number: string;
  supplierId: string;
  signedOn: string;
  lines: ContractLineInput[];
}

export interface ContractHeader extends Omit<ContractDraftInput, 'lines'> {
  contractId: string;
  supplierName: string;
  supplierCode: string;
  status: PurchaseContractStatus;
  version: number;
  activatedBy: string | null;
  activatedByName: string | null;
  activatedAt: string | null;
}

export interface ContractAllocation extends Omit<ContractAllocationInput, 'coilCount'> {
  planId: string;
  planNumber: string;
  department: string;
  planLinePosition: number;
  availableQuantity: string;
  acceptedQuantity: string;
  coilCount: number | null;
}

export interface ContractLine extends Omit<ContractLineInput, 'contractLineId' | 'allocations'> {
  contractLineId: string;
  product: {
    materialName: string;
    specification: Omit<PurchasePlanLineInput, 'planLineId' | 'materialName' | 'quantity'>;
  };
  allocations: ContractAllocation[];
  acceptedQuantity: string;
  outstandingQuantity: string;
  acceptedCoilCount: number | null;
  coilCountComplete: boolean;
}

export interface ContractDetail extends ContractHeader {
  lines: ContractLine[];
  receiptProgress: { unit: string; signedQuantity: string; acceptedQuantity: string; outstandingQuantity: string; excessQuantity: string }[];
  recentReceipts: { receiptId: string; deliveryNo: string; arrivedAt: string; status: ReceiptStatus }[];
  closure: {
    type: 'SHORT' | 'FULFILLED';
    reason: string | null;
    closedBy: string;
    closedByName: string | null;
    closedAt: string;
    requestedVersion: number;
    resultVersion: number;
  } | null;
}

export interface ContractFilters {
  keyword?: string;
  status?: PurchaseContractStatus;
  supplierId?: string;
  planId?: string;
}

const contractsUrl = '/purchase/contracts';
const contractUrl = (id: string) => `${contractsUrl}/${encodeURIComponent(id)}`;

export function fetchPurchaseContracts(params: ContractFilters & { page: number; size: number }, signal: AbortSignal) {
  return request<{ items: ContractHeader[]; page: number; size: number; total: number }>({ url: contractsUrl, params, signal });
}

export function fetchPurchaseContract(id: string, signal: AbortSignal) {
  return request<ContractDetail>({ url: contractUrl(id), signal });
}

export function createPurchaseContract(data: ContractDraftInput) {
  return request<ContractDetail>({ url: contractsUrl, method: 'post', data });
}

export function updatePurchaseContract(id: string, data: ContractDraftInput & { version: number }) {
  return request<ContractDetail>({ url: contractUrl(id), method: 'put', data });
}

export function activatePurchaseContract(id: string, data: { version: number; requestId: string }) {
  return request<ContractDetail>({ url: `${contractUrl(id)}/activate`, method: 'post', data });
}

export function closePurchaseContract(id: string, data: { version: number; requestId: string; reason?: string }) {
  return request<ContractDetail>({ url: `${contractUrl(id)}/close`, method: 'post', data });
}

export type ReceiptStatus = 'DRAFT' | 'PENDING_REVIEW' | 'NEEDS_ACTION' | 'POSTED' | 'PENDING_CORRECTION' | 'RETURNED';
export type ReceiptDecision = 'ACCEPT' | 'REJECT';
export interface ReceiptReviewInput {
  version: number;
  contractVersion: number;
  requestId: string;
  decision: ReceiptDecision;
  reason: string;
}

export interface ReceiptOverage {
  contractLineId: string;
  planLineId: string | null;
  unit: string;
  signedQuantity: string;
  acceptedQuantity: string;
  proposedQuantity: string;
  projectedQuantity: string;
  excessQuantity: string;
}

interface ReceiptReviewContext {
  contractVersion: number;
  overages: ReceiptOverage[];
}

interface ReceiptReversal {
  originalVersion: number;
  reason: string;
  contractVersion: number;
  contractProgress: ContractDetail['receiptProgress'];
}

export interface ReceiptAllocationInput {
  planLineId: string;
  quantity: string;
}

export interface ReceiptLineInput {
  contractLineId: string;
  weighedQuantity: string;
  acceptedQuantity: string;
  returnedQuantity: string;
  acceptedCoilCount?: number | null;
  returnReason?: string | null;
  allocations: ReceiptAllocationInput[];
}

export interface ReceiptInput {
  deliveryNo: string;
  arrivedAt: string;
  lines: ReceiptLineInput[];
}

export interface ReceiptHeader extends Omit<ReceiptInput, 'lines'> {
  receiptId: string;
  contractId: string;
  contractNumber: string;
  supplierName: string;
  status: ReceiptStatus;
  version: number;
}

export interface ReceiptBatchQuantity {
  unit: string;
  weighedQuantity: string;
  acceptedQuantity: string;
  returnedQuantity: string;
  acceptedCoilCount: number | null;
  coilCountComplete: boolean;
}

export interface ReceiptListItem extends ReceiptHeader {
  quantities: ReceiptBatchQuantity[];
}

interface ReceiptLine extends ReceiptLineInput {
  unallocatedQuantity: string;
  allocations: (ReceiptAllocationInput & {
    planId: string;
    planNumber: string;
    planLinePosition: number;
    department: string;
  })[];
}

export interface ReceiptDetail extends ReceiptHeader {
  lines: ReceiptLine[];
  pendingReview: ReceiptReviewContext | null;
  lastReversal: ReceiptReversal | null;
  history: {
    action: 'SUBMIT' | 'REVIEW' | 'REVERSE';
    actorId: string;
    actorName: string | null;
    occurredAt: string;
    resultVersion: number;
    snapshot: {
      receipt: ReceiptHeader;
      lines: ReceiptLine[];
      reviewContext: ReceiptReviewContext | null;
      review: { decision: ReceiptDecision; reason: string } | null;
      correction: boolean;
      reversal: ReceiptReversal | null;
    };
  }[];
}

export interface ReceiptFilters {
  keyword?: string;
  contractId?: string;
  status?: ReceiptStatus;
}

const receiptsUrl = '/purchase/receipts';
const receiptUrl = (id: string) => `${receiptsUrl}/${encodeURIComponent(id)}`;

export function fetchReceipts(params: ReceiptFilters & { page: number; size: number }, signal: AbortSignal) {
  return request<{ items: ReceiptListItem[]; page: number; size: number; total: number }>({ url: receiptsUrl, params, signal });
}

export function fetchReceipt(id: string, signal: AbortSignal) {
  return request<ReceiptDetail>({ url: receiptUrl(id), signal });
}

export function createReceipt(contractId: string, data: ReceiptInput) {
  return request<ReceiptDetail>({ url: `${contractUrl(contractId)}/receipts`, method: 'post', data });
}

export function updateReceipt(id: string, data: ReceiptInput & { version: number }) {
  return request<ReceiptDetail>({ url: receiptUrl(id), method: 'put', data });
}

export function submitReceipt(id: string, data: { version: number; requestId: string }) {
  return request<ReceiptDetail>({ url: `${receiptUrl(id)}/submit`, method: 'post', data });
}

export function reviewReceipt(id: string, data: ReceiptReviewInput) {
  return request<ReceiptDetail>({ url: `${receiptUrl(id)}/review`, method: 'post', data });
}

export function reverseReceipt(id: string, data: { version: number; requestId: string; reason: string }) {
  return request<ReceiptDetail>({ url: `${receiptUrl(id)}/reverse`, method: 'post', data });
}

interface ReceiptPreparation {
  preparationId: string;
  sourceVersion: number;
  status: 'ACTIVE' | 'CANCELLED' | 'COMPLETED';
  reason: string;
  startedBy: string;
  startedAt: string;
  reversalStarted: boolean;
  finishReason: string | null;
  finishedBy: string | null;
  finishedAt: string | null;
}

export interface ReceiptPreparationProgress {
  receiptId: string;
  sourceVersion: number;
  preparation: ReceiptPreparation | null;
  history: ReceiptPreparation[];
  confirmedInbounds: number;
  reversedInbounds: number;
  blockedLines: Array<{ inboundId: string; contractLineId: string; batchId: string; locationId: string; locationCode: string; unit: string;
    requiredQuantity: string; onHandQuantity: string; shortageQuantity: string; unreturnedQuantity: string; frozen: boolean }>;
  remainingStock: Array<{ batchId: string; locationId: string; locationCode: string; unit: string; quantity: string }>;
}

export function fetchReceiptPreparation(id: string, signal?: AbortSignal) {
  return request<ReceiptPreparationProgress>({ url: `${receiptUrl(id)}/correction-preparation`, signal });
}

export function saveReceiptPreparation(id: string, data: { version: number; requestId: string; reason: string; preparationId?: string }, cancel: boolean) {
  return request<ReceiptPreparationProgress>({ url: `${receiptUrl(id)}/correction-preparation${cancel ? '/cancel' : ''}`,
    method: 'post', data });
}
