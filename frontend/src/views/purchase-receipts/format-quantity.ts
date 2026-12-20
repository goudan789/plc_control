const integers = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 0 });

export function formatReceiptQuantity(quantity: string | number) {
  if (typeof quantity === 'number') return integers.format(quantity);

  const [integer, fraction = ''] = quantity.split('.');
  const decimal = fraction.replace(/0+$/, '');
  const grouped = integers.format(BigInt(integer));
  return decimal ? `${grouped}.${decimal}` : grouped;
}
