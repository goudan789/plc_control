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
