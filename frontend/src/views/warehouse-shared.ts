import type { MaterialSpecification } from '@/service/api/warehouse';

const timeFormatter = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short' });

export function warehouseTime(value: string | null) {
  return value ? timeFormatter.format(new Date(value)) : '—';
}

export function isPositiveWarehouseQuantity(value: string) {
  return /^\d{1,12}(\.\d{1,3})?$/.test(value) && Number(value) > 0;
}

export function specificationLabel(spec: MaterialSpecification) {
  const dimensions = [
    spec.widthMm ? '宽 ' + spec.widthMm + ' mm' : null,
    spec.thicknessMm ? '厚 ' + spec.thicknessMm + ' mm' : null,
    spec.widthToleranceMm ? '宽公差 ' + spec.widthToleranceMm : null,
    spec.thicknessToleranceMm ? '厚公差 ' + spec.thicknessToleranceMm : null
  ];
  return [spec.material, spec.grade, ...dimensions].filter(Boolean).join(' · ') || '—';
}

export function requestIds() {
  const pending = new Map<string, string>();
  const keyFor = (action: string, body: object) => action + JSON.stringify(body);
  return {
    for(action: string, body: object) {
      const key = keyFor(action, body);
      const id = pending.get(key) ?? crypto.randomUUID();
      pending.set(key, id);
      return id;
    },
    acknowledge(action: string, body: object) {
      pending.delete(keyFor(action, body));
    },
    clear() {
      pending.clear();
    }
  };
}
