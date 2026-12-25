// The sentences that a till has to say without a connection. Those of `pos.` codes are the server's own, word for word.

const TEXTS = {
  en: {
    "till.offline": "there is no connection to the server; try again when it is back",
    "till.sign-in": "sign in first",
    "till.sign-in-failed": "signing in did not work; try again",
    "till.no-tenant": "this account does not belong to any shop; ask the administrator",
    "till.outbox-not-empty": "{count} receipts of this cashier have not reached the server yet; send them before the cash is counted",
    "till.storage-failed": "this device could not save it, so it did not happen; free some space or reload the page, and try again",
    "till.wrong-phase": "this is not possible now",
    "till.return-pending": "the connection broke, and it is not known yet whether the return was saved; do not hand out money until it shows as sent",
    "till.receipt-unknown": "this receipt is neither on this device nor on the server",
    "till.unexpected": "something unexpected went wrong; try again, and tell the administrator if it stays",
    "pos.payment.amount-invalid": "field '{field}' must be an amount above 0",
    "pos.payment.change-only-from-cash": "field '{field}': only cash that a customer hands over can be more than the amount, with change given back",
    "pos.payment.method-not-taken": "field '{field}': the register of this shift does not take {method}",
    "pos.payment.not-confirmed": "field '{field}': say that you have seen the transfer before you take a VietQR payment",
    "pos.payment.tendered-too-little": "field '{field}' must be at least the amount of {amount}",
    "pos.payment.total-differs": "field '{field}': the payments come to {paid} and the total is {total}",
    "pos.shift.already-open": "field '{field}': register {register} already has an open shift",
    "pos.sale.not-your-shift": "field '{field}': '{shift}' is not a shift that you opened",
    "pos.return.not-allowed": "only a store manager or an admin may take goods back",
    "pos.price-book.rules-unknown": "price book {version} was made for price rules {rules}, which this server does not know",
    "pos.cart.amount-too-large": "the receipt is too large: before discounts it may come to at most {max} of the smallest currency unit",
    "pos.cart.empty": "the receipt has no lines",
    "pos.cart.item-unknown": "item {item} is not in this price book",
    "pos.cart.lines-too-many": "a receipt has at most {max} lines; split it into two",
    "pos.cart.option-repeated": "item {item}: option {option} is chosen more than once",
    "pos.cart.option-unknown": "item {item}: there is no option {option}",
    "pos.cart.options-too-few": "item {item}: choose at least {min} from {group}",
    "pos.cart.options-too-many": "item {item}: choose at most {max} from {group}",
    "pos.cart.quantity-invalid": "item {item}: the quantity must be a whole number from 1 to {max}, not {value}",
    "pos.cart.two-sizes": "item {item}: choose one size only",
  },
  vi: {
    "till.offline": "không kết nối được máy chủ; hãy thử lại khi có mạng",
    "till.sign-in": "hãy đăng nhập trước",
    "till.sign-in-failed": "đăng nhập không thành công; hãy thử lại",
    "till.no-tenant": "tài khoản này không thuộc cửa hàng nào; hãy hỏi quản trị viên",
    "till.outbox-not-empty": "còn {count} phiếu của thu ngân này chưa gửi lên máy chủ; hãy gửi hết trước khi đếm tiền",
    "till.storage-failed": "thiết bị không lưu được nên thao tác chưa được thực hiện; hãy giải phóng bộ nhớ hoặc tải lại trang rồi thử lại",
    "till.wrong-phase": "lúc này chưa thực hiện được thao tác này",
    "till.return-pending": "mất kết nối nên chưa biết phiếu trả hàng đã được lưu hay chưa; đừng trả tiền cho khách đến khi phiếu báo đã gửi",
    "till.receipt-unknown": "không tìm thấy phiếu này trên thiết bị và trên máy chủ",
    "till.unexpected": "có lỗi ngoài dự kiến; hãy thử lại, nếu vẫn lỗi thì báo quản trị viên",
    "pos.payment.amount-invalid": "trường '{field}' phải là số tiền lớn hơn 0",
    "pos.payment.change-only-from-cash": "trường '{field}': chỉ tiền mặt khách đưa mới được nhiều hơn số tiền phải trả, và phần dư được thối lại",
    "pos.payment.method-not-taken": "trường '{field}': quầy của ca này không nhận {method}",
    "pos.payment.not-confirmed": "trường '{field}': hãy xác nhận bạn đã thấy khoản chuyển trước khi nhận thanh toán VietQR",
    "pos.payment.tendered-too-little": "trường '{field}' phải ít nhất bằng số tiền {amount}",
    "pos.payment.total-differs": "trường '{field}': các khoản thanh toán cộng lại là {paid} còn tổng tiền là {total}",
    "pos.shift.already-open": "trường '{field}': quầy {register} đang có một ca mở",
    "pos.sale.not-your-shift": "trường '{field}': '{shift}' không phải là ca do bạn mở",
    "pos.return.not-allowed": "chỉ quản lý cửa hàng hoặc quản trị viên được nhận trả hàng",
    "pos.price-book.rules-unknown": "bảng giá {version} được lập theo quy tắc tính giá {rules} mà máy chủ này không biết",
    "pos.cart.amount-too-large": "hóa đơn quá lớn: trước giảm giá, tổng tiền tối đa là {max} đơn vị tiền nhỏ nhất",
    "pos.cart.empty": "hóa đơn chưa có món nào",
    "pos.cart.item-unknown": "mặt hàng {item} không có trong bảng giá này",
    "pos.cart.lines-too-many": "hóa đơn có tối đa {max} dòng; hãy tách thành hai hóa đơn",
    "pos.cart.option-repeated": "mặt hàng {item}: tùy chọn {option} được chọn nhiều lần",
    "pos.cart.option-unknown": "mặt hàng {item}: không có tùy chọn {option}",
    "pos.cart.options-too-few": "mặt hàng {item}: cần chọn ít nhất {min} trong nhóm {group}",
    "pos.cart.options-too-many": "mặt hàng {item}: chỉ được chọn tối đa {max} trong nhóm {group}",
    "pos.cart.quantity-invalid": "mặt hàng {item}: số lượng phải là số nguyên từ 1 đến {max}, không phải {value}",
    "pos.cart.two-sizes": "mặt hàng {item}: chỉ được chọn một cỡ",
  },
};

/** The sentence for {@code code}, with what {@code params} say about it. */
export function text(language, code, params = {}) {
  const texts = TEXTS[language] ?? TEXTS.vi;
  const sentence = texts[code] ?? texts['till.unexpected'];
  return sentence.replace(/\{([\w-]+)\}/g, (all, name) => params[name] ?? all);
}

export { TEXTS };
