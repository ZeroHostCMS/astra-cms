// The menu of an invented café, in the form of a price book.

const coffee = [['CF-DEN', 'Cà phê đen', 25], ['CF-SUA', 'Cà phê sữa', 29], ['BAC-XIU', 'Bạc xỉu', 32], ['CF-MUOI', 'Cà phê muối', 35], ['CF-TRUNG', 'Cà phê trứng', 42], ['CF-DUA', 'Cà phê cốt dừa', 45],
  ['ESPRESSO', 'Espresso', 35], ['AMERICANO', 'Americano', 39], ['LATTE', 'Latte', 49], ['CAPPUCCINO', 'Cappuccino', 49], ['COLD-BREW', 'Cold brew cam sả', 55]];
const tea = [['TRA-DAO', 'Trà đào cam sả', 45], ['TRA-VAI', 'Trà vải hoa hồng', 45], ['TRA-CHANH', 'Trà chanh giã tay', 29], ['TRA-SEN', 'Trà sen vàng', 49], ['TRA-OLONG', 'Trà ô long sữa', 45], ['TRA-SUA', 'Trà sữa truyền thống', 42], ['TRA-GUNG', 'Trà gừng mật ong', 35]];
const blended = [['DA-XAY-OREO', 'Đá xay cookies', 55], ['MATCHA-XAY', 'Matcha đá xay', 59], ['SINH-TO-BO', 'Sinh tố bơ', 49], ['SINH-TO-XOAI', 'Sinh tố xoài', 45], ['SUA-CHUA', 'Sữa chua đánh đá', 35]];
const juice = [['EP-CAM', 'Nước cam ép', 45], ['EP-DUA-HAU', 'Nước ép dưa hấu', 39], ['DUA-TUOI', 'Dừa tươi', 35], ['CHANH-DAY', 'Chanh dây', 35]];
const bakery = [['BM-THIT', 'Bánh mì thịt nguội', 35], ['BM-TRUNG', 'Bánh mì trứng ốp la', 30], ['CROISSANT', 'Bánh sừng bò bơ', 32], ['TIRAMISU', 'Tiramisu', 45], ['BONG-LAN', 'Bánh bông lan trứng muối chà bông', 39], ['FLAN', 'Bánh flan', 18], ['COOKIE', 'Bánh quy yến mạch', 15]];
const bottled = [['NUOC-SUOI', 'Nước suối', 10], ['COCA', 'Coca-Cola lon', 18], ['SODA', 'Soda chanh lon', 20], ['CF-GOI', 'Cà phê hạt rang 250 g', 145]];

const of = (group, tax, list) => list.map(([code, title, price]) => ({ code, title, group, price: price * 1000, tax }));

export function fakeBook({ items: wanted = 0, currency = 'VND', empty = false, fetchedAt = new Date().toISOString(), old = false } = {}) {
  const items = empty ? [] : [...of('COFFEE', 'VAT8', coffee), ...of('TEA', 'VAT8', tea), ...of('BLENDED', 'VAT8', blended), ...of('JUICE', 'VAT8', juice), ...of('BAKERY', 'VAT8', bakery), ...of('BOTTLED', 'VAT10', bottled)];
  for (let n = 1; items.length < wanted; n++) items.push({ code: 'MON-' + n, title: `Món thử số ${n}`, group: ['COFFEE', 'TEA', 'BLENDED', 'JUICE', 'BAKERY', 'BOTTLED'][n % 6], price: 20000 + (n % 40) * 1000, tax: 'VAT8' });
  return {
    version: 'PB-FAKE-1', fetchedAt, old, rules: 1, currency, tax_method: 'Deduction',
    taxes: [{ code: 'VAT8', label: 'VAT 8%', rate: '8' }, { code: 'VAT10', label: 'VAT 10%', rate: '10' }],
    groups: empty ? [] : [{ code: 'COFFEE', title: 'Cà phê' }, { code: 'TEA', title: 'Trà' }, { code: 'BLENDED', title: 'Đá xay' }, { code: 'JUICE', title: 'Nước ép' }, { code: 'BAKERY', title: 'Bánh' }, { code: 'BOTTLED', title: 'Đóng chai' }],
    items,
    modifiers: [
      { code: 'SIZE', title: 'Cỡ ly', min: 1, max: 1, groups: ['COFFEE', 'TEA', 'BLENDED'], options: [{ code: 'SIZE:S', title: 'Nhỏ', price: 0, sized: true }, { code: 'SIZE:M', title: 'Vừa', price: 6000, sized: true }, { code: 'SIZE:L', title: 'Lớn', price: 10000, sized: true }] },
      { code: 'TEMP', title: 'Nóng hay đá', min: 1, max: 1, groups: ['COFFEE'], options: [{ code: 'TEMP:ICED', title: 'Đá', price: 0 }, { code: 'TEMP:LESS', title: 'Ít đá', price: 0 }, { code: 'TEMP:HOT', title: 'Nóng', price: 0 }] },
      { code: 'SUGAR', title: 'Đường', min: 1, max: 1, groups: ['TEA'], options: [{ code: 'SUGAR:100', title: '100%', price: 0 }, { code: 'SUGAR:70', title: '70%', price: 0 }, { code: 'SUGAR:50', title: '50%', price: 0 }, { code: 'SUGAR:0', title: 'Không đường', price: 0 }] },
      { code: 'TOPPING', title: 'Topping', min: 0, max: 2, groups: ['TEA', 'BLENDED'], options: [{ code: 'TOPPING:PEARL', title: 'Trân châu đen', price: 8000 }, { code: 'TOPPING:WHITE', title: 'Trân châu trắng', price: 8000 }, { code: 'TOPPING:JELLY', title: 'Thạch cà phê', price: 7000 }, { code: 'TOPPING:PEACH', title: 'Đào miếng', price: 10000 }, { code: 'TOPPING:CREAM', title: 'Kem phô mai', price: 12000 }] },
      { code: 'WARM', title: 'Hâm nóng', min: 0, max: 1, items: ['CROISSANT', 'BM-THIT', 'BM-TRUNG'], options: [{ code: 'WARM:YES', title: 'Hâm nóng', price: 0 }] },
    ],
    promotions: [
      { name: 'PRM-00002', title: 'Combo sáng: cà phê + bánh sừng bò', priority: 5, kind: 'Combo', amount: 55000, combo: [{ item: 'CROISSANT', qty: 1 }, { item: 'CF-SUA', qty: 1 }], first: '2026-01-01' },
      { name: 'PRM-00001', title: 'Giảm 10% các món trà', priority: 1, kind: 'PercentOff', percent: '10', groups: ['TEA'], first: '2026-01-01' },
    ],
  };
}
