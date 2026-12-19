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
