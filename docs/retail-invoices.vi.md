# Hóa đơn điện tử của phiếu bán hàng

[English](retail-invoices.md)

Mỗi phiếu đã duyệt của cửa hàng có một `PosInvoice`, và một plugin quốc gia lo việc phát hành ở chế độ nền. Trang này dành cho những người vận hành phần đó: người quản trị máy chủ, chủ cửa hàng và kế toán. Những gì đang chạy được liệt kê trong [những gì chạy được hôm nay](what-runs-today.vi.md); cách plugin hoạt động nằm trong [hướng dẫn các tầng plugin](plugin-tiers.md).

**Chưa ai xác nhận phần này đáp ứng luật của một quốc gia nào.** Plugin cho SePay eInvoice tại Việt Nam được viết theo tài liệu công khai của SePay, đọc ngày 25 tháng 12 năm 2026. Đến nay plugin mới chỉ kết nối với một bản mô phỏng SePay.

## Nhập thông tin đăng nhập của cửa hàng

Việc này do người quản trị máy chủ làm. Cửa hàng chưa tự làm được.

Máy chủ đọc các giá trị từ các tệp trong một thư mục, mặc định là `/etc/astra/partners`, hoặc thư mục ghi trong `ASTRA_PARTNERS_DIRECTORY`. Mỗi giá trị là một tệp, và tên tệp cho biết giá trị thuộc về ai: `<tenant>.<ID plugin>.<tên>`. Plugin của SePay, `retail-einvoice-sepay`, đọc các tên sau:

| Tên | Bắt buộc | Ý nghĩa |
| --- | --- | --- |
| `sandbox-client-id`, `sandbox-client-secret` | có | Quyền truy cập sandbox của SePay. Khi duyệt plugin, hệ thống luôn chạy thử ở đó |
| `production-client-id`, `production-client-secret` | khi phát hành hóa đơn thật | Quyền truy cập dịch vụ thật |
| `environment` | không | Mặc định là `sandbox`. Chỉ khi ghi `production` thì mới có hóa đơn thật |
| `sandbox-account`, `production-account` | khi có nhiều tài khoản | ID của tài khoản hóa đơn được dùng tại SePay |
| `sandbox-series`, `production-series` | khi có nhiều ký hiệu | Ký hiệu được dùng, ví dụ `C26TSE`. Ký hiệu thay đổi mỗi năm nên mỗi năm phải sửa lại |

Trên Kubernetes, thư mục này là Secret `astra-partners`, được `deploy/k8s/base/astra-server.yaml` gắn vào khi có. Hãy ghi mỗi giá trị vào một tệp riêng nằm ngoài kho mã nguồn, để giá trị không lưu lại trong lịch sử dòng lệnh, rồi tạo Secret từ các tệp đó. `my-shop` là tên tenant:

```bash
umask 077 && mkdir -p ~/astra-partners && cd ~/astra-partners
# Dùng trình soạn thảo ghi client ID và secret mà SePay cấp cho cửa hàng vào hai tệp:
#   my-shop.retail-einvoice-sepay.sandbox-client-id
#   my-shop.retail-einvoice-sepay.sandbox-client-secret
kubectl -n astra create secret generic astra-partners --from-file=. --dry-run=client -o yaml \
  | kubectl -n astra apply --server-side --force-conflicts -f -
```

Sau này cũng dùng lệnh này để thay Secret. Hãy giữ tệp của mọi cửa hàng trong cùng thư mục, vì tệp nào thiếu thì giá trị đó bị xóa khỏi Secret. Không cần khởi động lại máy chủ: Kubernetes đưa thay đổi vào các pod đang chạy, thường trong khoảng một phút, và mỗi lần gọi đều đọc lại các tệp.

Plugin chỉ nhận các giá trị của chính nó, và chỉ của tenant đang được phục vụ. Máy chủ không để các giá trị này xuất hiện trong nhật ký, thông báo lỗi, API và câu trả lời cho tác tử AI. Chúng không nằm trong cơ sở dữ liệu. Người có quyền đọc Secret trong namespace, hoặc chạy lệnh trong pod, vẫn đọc được; vì vậy hãy giới hạn cả hai quyền này và bật mã hóa Secret khi lưu trữ trong cụm.

## Chạy thử một lần với sandbox của SePay

Chưa ai làm việc này. Hãy làm trước khi phát hành hóa đơn thật đầu tiên.

1. Xin SePay cấp client ID và client secret cho sandbox, rồi nhập như trên. Không ghi `environment`.
2. Tạo các plugin bằng `scripts/build-plugins.sh`. Dùng `retail-einvoice-sepay-1.0.0.jar`, không dùng tệp có tên kết thúc bằng `-sandbox.jar`: tệp đó dành cho bản mô phỏng.
3. Tạo `Company` của tenant với mã số thuế và phương pháp tính thuế, rồi đề xuất tệp jar thành một `AppRelease` cho slot `einvoice.retail`. Quản trị viên duyệt. Lúc này máy chủ gửi ba phiếu chạy thử đến sandbox và gửi lại hai phiếu trong số đó. Nếu việc duyệt bị từ chối, câu trả lời cho biết lý do.
4. Bán một món tại máy bán hàng, rồi nhận trả lại một phần.
5. Sau vài phút, mở cả hai tài liệu `PosInvoice`. Cả hai phải ở trạng thái `Issued` và không bị đánh dấu cần kế toán kiểm tra.
6. So sánh với trang của SePay: số, ký hiệu, ngày, người mua, từng dòng, tiền VAT và tổng tiền; phiếu trả phải là hóa đơn điều chỉnh mang số âm và ghi rõ hóa đơn đầu tiên.
7. Bán thêm một phiếu cho người mua có mã số thuế và một phiếu có giảm giá. So sánh lại và đưa kết quả cho kế toán xem.
8. Đọc `reason` để tìm những điểm khác với tài liệu. Nếu SePay trả lời khác với tài liệu thì phải sửa plugin.

Sau đó mới nhập các giá trị `production-…` và ghi `production` vào `environment`.

## Phiếu chưa có hóa đơn

Quản lý cửa hàng, kế toán và quản trị viên xem được danh sách này. Mọi phiếu trong đó có `open` là true, còn `reason_code` cho biết đang vướng gì:

```
GET /api/doc/PosInvoice?open=true
GET /api/doc/PosInvoice?open=true&reason_code=retail-einvoice-sepay.another-day
```

| `reason_code` | Cần làm gì |
| --- | --- |
| `retail-einvoice-sepay.setting-missing`, `.login-refused` | Người quản trị máy chủ nhập thông tin đăng nhập. Hệ thống tự gửi các hóa đơn |
| `retail-einvoice-sepay.quota`, `.account-blocked` | Mua thêm hạn mức, hoặc giải quyết với SePay. Hệ thống tự gửi các hóa đơn trong khoảng mười phút |
| `retail-einvoice-sepay.another-day` | SePay chỉ nhận hóa đơn mang ngày hôm nay. Kế toán quyết định ngày nào là đúng. Nếu là hôm nay, nhập vào `invoice_date` rồi lưu |
| `retail-einvoice-sepay.refused` | Đọc `reason`, sửa thông tin người mua hoặc hàng hóa, rồi lưu |
| `retail-einvoice-sepay.unconfirmed`, `.not-issued` | SePay không biết hóa đơn đã được lập hay chưa. Xem bên dưới |
| `pos.invoice.other-provider` | Một nhà cung cấp khác có thể đã lập hóa đơn. Xem bên dưới |

**Khi có thể đã có hóa đơn, hệ thống không tự gửi lần thứ hai.** Hãy hỏi nhà cung cấp theo mã phiếu, cũng là tên của tài liệu. Nếu nhà cung cấp xác nhận chưa có hóa đơn, kế toán hoặc quản trị viên ghi điều đó vào `resend_reason` rồi lưu. Lý do được giữ trong `releases` cùng tên người và thời điểm, và hóa đơn được gửi lại. Nếu đã có hóa đơn thì không làm việc này, vì phiếu sẽ có hai hóa đơn. Quản lý cửa hàng và tác tử AI không làm được việc này.

`to_check` là true với hóa đơn đã phát hành nhưng không khớp với phiếu. Plugin kiểm tra số tiền trước khi gửi và từ chối nếu sẽ không khớp, nên trường hợp này hiếm khi xảy ra. Xem danh sách bằng `GET /api/doc/PosInvoice?to_check=true`.

## Dùng loại hóa đơn nào

Việt Nam có hóa đơn khởi tạo từ máy tính tiền và hóa đơn điện tử thông thường có mã của cơ quan thuế. Các trang công khai của SePay chỉ mô tả hóa đơn thông thường có mã và không nhắc đến loại kia.

- **Lý do dùng được hóa đơn thông thường:** theo cách chúng tôi đọc Nghị định 254/2026 vào ngày 25 tháng 12 năm 2026, người bán đã đăng ký hóa đơn điện tử thông thường không bắt buộc đăng ký thêm hóa đơn từ máy tính tiền. Chúng tôi không tìm thấy nhóm quán cà phê hay cửa hàng ăn uống nhỏ nào bị cấm dùng loại này.
- **Điểm bất lợi:** người bán chỉ đăng ký hóa đơn từ máy tính tiền phải thay đổi đăng ký trước. Mỗi hóa đơn thông thường cần chữ ký số. Mã do cơ quan thuế cấp, nên khi mất kết nối thì chưa có hóa đơn hoàn chỉnh.

Đây là cách hiểu của chúng tôi, không phải lời tư vấn. Trước khi dùng plugin, hãy hỏi kế toán xem cửa hàng đã đăng ký loại nào.

## Những gì còn thiếu

- Cửa hàng chưa tự nhập được thông tin đăng nhập.
- Chưa thay thế được hóa đơn đã phát hành mà có sai sót. Hãy làm việc này trên trang của nhà cung cấp.
- Khi nhiều phiếu cần mang ngày khác, phải lưu từng phiếu.
- Không có cảnh báo khi hóa đơn phải chờ hoặc cần kiểm tra. Phải có người xem các danh sách.
- Chưa theo dõi việc cơ quan thuế xử lý hóa đơn sau khi đã tiếp nhận.
- Dòng không có thuế suất được gửi là không chịu thuế. Đây là giả định mà kế toán phải xác nhận.
- Phiếu có từ trước tính năng này không có hóa đơn, và phiếu trả của chúng cũng không lập hóa đơn được.
