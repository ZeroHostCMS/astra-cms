# Hóa đơn điện tử của phiếu bán hàng

[English](retail-invoices.md)

Mỗi phiếu đã duyệt của cửa hàng có một `PosInvoice`, và một plugin quốc gia lo việc phát hành ở chế độ nền. Trang này dành cho những người vận hành phần đó: người quản trị máy chủ, chủ cửa hàng và kế toán. Những gì đang chạy được liệt kê trong [những gì chạy được hôm nay](what-runs-today.vi.md); cách plugin hoạt động nằm trong [hướng dẫn các tầng plugin](plugin-tiers.md).

**Chưa ai xác nhận phần này đáp ứng luật của một quốc gia nào.** Plugin cho SePay eInvoice tại Việt Nam được viết theo tài liệu công khai của SePay, đọc ngày 25 tháng 12 năm 2026. Đến nay plugin mới chỉ kết nối với một bản mô phỏng SePay.

## Nhập thông tin đăng nhập của cửa hàng

Việc này do người quản trị máy chủ làm. Cửa hàng chưa tự làm được.

Máy chủ đọc các giá trị từ các tệp trong một thư mục, mặc định là `/etc/astra/partners`, hoặc thư mục ghi trong `ASTRA_PARTNERS_DIRECTORY`. Mỗi giá trị là một tệp, và tên tệp cho biết giá trị thuộc về ai: `<tenant>.<ID plugin>.<tên>`. Plugin của SePay, `retail-einvoice-sepay`, đọc các tên sau:

| Tên | Bắt buộc | Ý nghĩa |
| --- | --- | --- |
| `environment` | có | `production` để lập hóa đơn thật, `sandbox` để dùng thử. Không có giá trị mặc định: khi chưa nhập, hệ thống không lập hóa đơn cho phiếu nào |
| `sandbox-client-id`, `sandbox-client-secret` | có | Quyền truy cập sandbox của SePay. Khi duyệt plugin, hệ thống luôn chạy thử ở đó, dù `environment` ghi gì |
| `production-client-id`, `production-client-secret` | khi phát hành hóa đơn thật | Quyền truy cập dịch vụ thật |
| `sandbox-account`, `production-account` | khi có nhiều tài khoản | ID của tài khoản hóa đơn được dùng tại SePay |
| `sandbox-series`, `production-series` | khi có nhiều ký hiệu | Ký hiệu được dùng, ví dụ `C26TSE`. Ký hiệu thay đổi mỗi năm nên mỗi năm phải sửa lại |

Trên Kubernetes, thư mục này là Secret `astra-partners`, được `deploy/k8s/base/astra-server.yaml` gắn vào khi có. Hãy ghi mỗi giá trị vào một tệp riêng nằm ngoài kho mã nguồn, để giá trị không lưu lại trong lịch sử dòng lệnh, rồi tạo Secret từ các tệp đó. `my-shop` là tên tenant:

```bash
umask 077 && mkdir -p ~/astra-partners && cd ~/astra-partners
# Dùng trình soạn thảo ghi client ID và secret mà SePay cấp cho cửa hàng vào hai tệp đầu,
# và ghi chữ sandbox vào tệp thứ ba:
#   my-shop.retail-einvoice-sepay.sandbox-client-id
#   my-shop.retail-einvoice-sepay.sandbox-client-secret
#   my-shop.retail-einvoice-sepay.environment
kubectl -n astra create secret generic astra-partners --from-file=. --dry-run=client -o yaml \
  | kubectl -n astra apply --server-side --force-conflicts -f -
```

Sau này cũng dùng lệnh này để thay Secret. Hãy giữ tệp của mọi cửa hàng trong cùng thư mục, vì tệp nào thiếu thì giá trị đó bị xóa khỏi Secret. Riêng quyền truy cập thử của tenant demo `demo-cafe`, do `make k3d-up` nhập trên cụm ở máy bạn, thì vẫn còn. Không cần khởi động lại máy chủ: Kubernetes đưa thay đổi vào các pod đang chạy, thường trong khoảng một phút, và mỗi lần gọi đều đọc lại các tệp.

Nền tảng chỉ đưa cho plugin các giá trị của chính nó, và chỉ của tenant đang được phục vụ. Máy chủ không để các giá trị này xuất hiện trong nhật ký, thông báo lỗi, API và câu trả lời cho tác tử AI. Chúng không nằm trong cơ sở dữ liệu. Người có quyền đọc Secret trong namespace, hoặc chạy lệnh trong pod, vẫn đọc được; vì vậy hãy giới hạn cả hai quyền này và bật mã hóa Secret khi lưu trữ trong cụm.

**Một plugin đã được duyệt có thể đọc giá trị của mọi cửa hàng.** Plugin tầng 1 chạy bên trong máy chủ. Không có gì ngăn mã của plugin mở các tệp mà máy chủ mở được, trong đó có tệp của mọi tenant trên máy chủ đó. Lớp bảo vệ duy nhất là quản trị viên duyệt tệp jar, và quản trị viên của một tenant duyệt cho một máy chủ mà các tenant khác cũng dùng. Chỉ duyệt tệp jar do bạn tạo từ mã nguồn đã đọc, hoặc của người mà bạn sẵn sàng giao tất cả các giá trị này. Nếu quản trị viên của các tenant không tin nhau, hãy chạy riêng máy chủ cho từng tenant.

### Khi đổi tài khoản hoặc môi trường

Hóa đơn đang xử lý thuộc về client ID và môi trường đã nhận yêu cầu. Sau khi đổi, hóa đơn đó chuyển sang `Unclear`, vì tài khoản mới không biết đến nó. Nhập lại các giá trị cũ thì hệ thống tự làm tiếp; nếu không, hãy kiểm tra ở nơi cũ trước rồi quyết định như mô tả [bên dưới](#khi-có-thể-đã-có-hóa-đơn). Chỉ quyết định khi đã qua 130 phút kể từ lúc đổi, vì SePay có thể vẫn đang xử lý yêu cầu cuối; trong trường hợp này máy chủ không ngăn bạn. Để tránh việc này, hãy đợi đến khi không còn hóa đơn nào trong `GET /api/doc/PosInvoice?open=true` có `attempts` lớn hơn 0. Đổi secret của cùng client ID thì không ảnh hưởng gì.

## Chạy thử một lần với sandbox của SePay

Chưa ai làm việc này. Hãy làm trước khi phát hành hóa đơn thật đầu tiên.

1. Xin SePay cấp client ID và client secret cho sandbox, rồi nhập như trên, với `environment` là `sandbox`.
2. Tạo các plugin bằng `scripts/build-plugins.sh`. Dùng `retail-einvoice-sepay-1.0.0.jar`, không dùng tệp có tên kết thúc bằng `-sandbox.jar`: tệp đó dành cho bản mô phỏng và không lập được hóa đơn thật.
3. Tạo `Company` của tenant với mã số thuế và phương pháp tính thuế, rồi đề xuất tệp jar thành một `AppRelease` cho slot `einvoice.retail`. Quản trị viên duyệt. Lúc này máy chủ gửi ba phiếu chạy thử đến sandbox và gửi lại hai phiếu trong số đó. Nếu việc duyệt bị từ chối, câu trả lời cho biết lý do.
4. Bán một món tại máy bán hàng, rồi nhận trả lại một phần.
5. Sau vài phút, mở cả hai tài liệu `PosInvoice`. Cả hai phải ở trạng thái `Issued (test)`, `environment` là `Test` và `to_check` là false.
6. So sánh với trang của SePay: số, ký hiệu, ngày, người mua, từng dòng, tiền VAT và tổng tiền; phiếu trả phải là hóa đơn điều chỉnh mang số âm và ghi rõ hóa đơn đầu tiên.
7. Bán thêm một phiếu cho người mua có mã số thuế, một phiếu có giảm giá và một phiếu có combo, rồi nhận trả lại một phần của mỗi phiếu. So sánh lại và đưa kết quả cho kế toán xem.
8. Đọc `reason` để tìm những điểm khác với tài liệu. Nếu SePay trả lời khác với tài liệu thì phải sửa plugin.
9. Tìm hiểu SePay không tìm thấy một yêu cầu đang xử lý trong bao lâu. Gửi một hóa đơn qua API của SePay với `reference_code` do bạn tự đặt, rồi gọi `GET /v1/invoices/{reference_code}` vài giây một lần cho đến khi hết lỗi 404. Sau đó gửi lại cùng `reference_code`, một lần khi vẫn còn lỗi 404 và một lần sau đó, và xem SePay có từ chối bằng lỗi 409 hay không. Người [cho gửi lại một hóa đơn](#khi-có-thể-đã-có-hóa-đơn) cần biết cả hai điều này.
10. Xem chi tiết hóa đơn của phiếu trả qua API của SePay: `total_amount` và `tax_amount` có phải là số âm không? Các trang của SePay không nói rõ. Nếu không phải số âm, mọi phiếu trả đều có `to_check`, và phải sửa plugin. Hãy xem cả `buyer`, với một công ty, một chi nhánh có dấu gạch trong mã số thuế, một cá nhân và một người mua không cho thông tin gì: có đúng tên và mã số thuế đã gửi không? Nếu không, mọi hóa đơn như vậy đều có `to_check` với `other-buyer` hoặc `buyer-missing`.

### Những điều cần hỏi SePay

Một lần chạy thử không cho thấy thời gian dài nhất có thể xảy ra. Hãy hỏi SePay trước khi dùng plugin để lập hóa đơn thật:

- `GET /v1/invoices/{reference_code}` có thể trả về lỗi 404 trong bao lâu dù yêu cầu đã đến nơi? Có thể lâu hơn hai giờ không?
- Có thể có hóa đơn mà `GET /v1/invoices/{reference_code}` không bao giờ tìm thấy không, ví dụ sau một kết quả mà SePay không xác nhận được? Cửa hàng biết điều đó bằng cách nào?
- Yêu cầu thứ hai với cùng `reference_code` có luôn bị từ chối bằng lỗi 409 không, kể cả khi yêu cầu đầu còn đang được xử lý hoặc đã thất bại?
- Người mua có mã số thuế của công ty cần những trường nào, và mã số thuế của chi nhánh được viết thế nào: `0312345678-001` hay không có dấu gạch?
- Trong chi tiết hóa đơn, số tiền của hóa đơn điều chỉnh giảm có phải là số âm không?
- Những giá trị nào của `provider_status` nghĩa là cơ quan thuế đã từ chối hóa đơn?
- Yêu cầu thất bại vì hết hạn mức được diễn đạt thế nào, và có mã nào để nhận ra không?

Sau đó mới nhập các giá trị `production-…` và ghi `production` vào `environment`.

Hóa đơn của sandbox không có giá trị, nên các phiếu bán thử vẫn chưa có hóa đơn và vẫn nằm trong danh sách phiếu chưa có hóa đơn. Đổi môi trường không làm hệ thống gửi lại chúng. Xem danh sách bằng `GET /api/doc/PosInvoice?environment=Test`. Với mỗi phiếu là giao dịch thật, kế toán hoặc quản trị viên mở `PosInvoice` rồi lưu, và hệ thống lập hóa đơn thật. Phiếu trả chờ đến khi phiếu bán có hóa đơn thật. Ngày ghi trên hóa đơn cũng cần được quyết định: xem [ngày khác](#ngày-khác).

## Phiếu chưa có hóa đơn

Quản lý cửa hàng, kế toán và quản trị viên xem được danh sách này. Mọi phiếu trong đó có `open` là true, còn `reason_code` cho biết đang vướng gì:

```
GET /api/doc/PosInvoice?open=true
GET /api/doc/PosInvoice?open=true&reason_code=retail-einvoice-sepay.another-day
```

Các mã sau là của plugin. Trong tài liệu, chúng bắt đầu bằng `retail-einvoice-sepay.`:

| `reason_code` | Cần làm gì |
| --- | --- |
| `environment-missing`, `setting-missing`, `login-refused` | Người quản trị máy chủ nhập môi trường, hoặc client ID và secret |
| `quota`, `account-blocked` | Mua thêm hạn mức, hoặc giải quyết với SePay. Sau tối đa mười phút hệ thống mới gọi lại SePay |
| `no-series`, `several-series`, `several-accounts`, `no-account`, `store-unknown` | Người quản trị máy chủ nhập ký hiệu hoặc tài khoản được dùng, hoặc sửa lại tại SePay |
| `another-day` | SePay chỉ nhận hóa đơn mang ngày hôm nay. Kế toán quyết định ngày nào là đúng. Xem [ngày khác](#ngày-khác) |
| `refused` | Đọc `reason`, sửa thông tin người mua hoặc hàng hóa, rồi lưu |
| `buyer-name-missing` | Người mua cho mã số thuế của công ty nhưng không cho tên. Nhập tên rồi lưu |
| `quantity-too-fine`, `rate-unknown`, `not-exact` | SePay không thể hiện được phiếu này. [Hãy lập hóa đơn trên trang của SePay rồi nhập vào đây](#hóa-đơn-lập-trên-trang-của-nhà-cung-cấp) |
| `not-accepted` | Chưa cần làm gì. Đã có hóa đơn và cơ quan thuế chưa tiếp nhận |
| `never-accepted` | Cơ quan thuế đã từ chối hóa đơn, hoặc chưa tiếp nhận sau 130 phút. Hãy xem hóa đơn trên trang của SePay rồi [quyết định](#khi-có-thể-đã-có-hóa-đơn) |
| `lost` | Chưa cần làm gì. Không nhận được trả lời của SePay, và hệ thống đang tìm hóa đơn |
| `unanswered`, `unconfirmed`, `unknown-answer`, `request-unknown`, `taken`, `not-issued` | [Có thể đã có hóa đơn](#khi-có-thể-đã-có-hóa-đơn) |

Các mã sau là của nền tảng:

| `reason_code` | Cần làm gì |
| --- | --- |
| `pos.invoice.other-provider`, `pos.invoice.other-account`, `pos.invoice.provider-gone` | [Có thể đã có hóa đơn](#khi-có-thể-đã-có-hóa-đơn) ở nhà cung cấp khác, hoặc ở tài khoản hay môi trường khác |
| `pos.invoice.resend-refused` | Hóa đơn được yêu cầu lại và bị từ chối, còn yêu cầu trước [có thể đã tạo hóa đơn](#khi-có-thể-đã-có-hóa-đơn). `reason` cho biết lần này sai ở đâu |
| `pos.invoice.too-long` | Một yêu cầu chưa có kết quả sau hơn một ngày. [Có thể đã có hóa đơn](#khi-có-thể-đã-có-hóa-đơn) |
| `pos.invoice.only-test` | Hóa đơn được lập trong sandbox. Kế toán lưu tài liệu để lập hóa đơn thật |
| `pos.invoice.original-is-test` | Phiếu trả chờ hóa đơn thật của phiếu bán |
| `pos.invoice.original-recorded` | Hóa đơn của phiếu bán được nhập tay. Hãy điều chỉnh trên trang của nhà cung cấp, rồi nhập hóa đơn điều chỉnh |

Khi người quản trị máy chủ hoặc SePay đã xử lý xong, hệ thống tự gửi các hóa đơn, **nhưng chỉ trong ngày bán.** SePay chỉ nhận hóa đơn mang ngày hôm nay. Hóa đơn còn chờ lúc nửa đêm sẽ bị từ chối với `another-day`, và kế toán phải quyết định. Phiếu có giờ bán không thể đúng, do đồng hồ của thiết bị sai, cũng được xử lý như vậy khi phiếu đến máy chủ vào ngày khác ngày kinh doanh của ca. Nếu phiếu đến đúng ngày đó, hóa đơn mang giờ phiếu đến máy chủ.

`to_check` là true với hóa đơn đã phát hành nhưng không khớp với phiếu: khác số tiền (`differs`), hoặc khác tên hay mã số thuế của người mua (`other-buyer`). Khoảng trắng và chữ hoa, chữ thường không được tính là khác. `to_check` cũng là true khi SePay không cho biết số tiền (`amounts-missing`) hoặc người mua (`buyer-missing`). Hãy so sánh hóa đơn đó với phiếu trên trang của SePay. Plugin kiểm tra số tiền trước khi gửi và từ chối nếu sẽ không khớp, nên trường hợp này hiếm khi xảy ra. Người mua có thể khác khi hóa đơn được gửi lại với người mua đã sửa, rồi hóa đơn đầu tiên lại xuất hiện. Xem danh sách bằng `GET /api/doc/PosInvoice?to_check=true`.

### Ngày khác

Kế toán nhập ngày hôm nay vào `invoice_date` của `PosInvoice` rồi lưu. Để làm một lần cho mọi phiếu của một ngày, kế toán tạo `PosInvoiceDate` với `business_date`, `invoice_date` và `note`, có thể chọn một `store`, rồi duyệt. Tài liệu này áp dụng cho mọi phiếu của ngày đó chưa có và không thể đã có hóa đơn, mỗi lần tối đa 1.000 phiếu, kể cả phiếu chỉ có hóa đơn của sandbox. `changed` cho biết số hóa đơn được gửi, `left_out` cho biết số phiếu lúc đó vẫn chưa có hóa đơn. Nếu có hơn 1.000 phiếu, hãy duyệt thêm một tài liệu nữa. Hóa đơn có được mang ngày sau ngày bán hay không là điều kế toán phải biết.

### Khi có thể đã có hóa đơn

**Hệ thống không tự gửi lần thứ hai**, kể cả sau khi lưu hoặc khi có phiên bản plugin mới. Tài liệu ở trạng thái `Unclear`. Plugin chỉ coi là bị từ chối những trường hợp mà tài liệu của SePay nói rõ là chưa lập hóa đơn. Mọi trường hợp khác, kể cả khi SePay báo thất bại sau đó, đều để con người xem xét. Xem danh sách bằng `GET /api/doc/PosInvoice?status=Unclear`.

Điều này cũng đúng khi không nhận được trả lời nào. Khi đó plugin tìm hóa đơn trong 130 phút, lâu hơn thời gian SePay nói là cần để xử lý một yêu cầu. Nếu sau đó SePay vẫn trả về lỗi 404, tài liệu chuyển sang `Unclear`. Lỗi 404 không chứng minh rằng chưa có hóa đơn, vì SePay nói có thể đã lập hóa đơn mà không xác nhận được. Khi SePay báo đã có hóa đơn nhưng không tìm thấy, hoặc cơ quan thuế không tiếp nhận hóa đơn, tài liệu cũng chuyển sang `Unclear` sau 130 phút. Plugin vẫn tìm mười phút một lần, và hóa đơn nào xuất hiện thì được tự động ghi nhận.

Trong lúc một yêu cầu đang được xử lý, không ai gửi lại hoặc nhập hóa đơn được; máy chủ từ chối cho đến khi tài liệu ở trạng thái `Issued`, `Refused` hoặc `Unclear`. Việc này kéo dài nhiều nhất một ngày, dù nhà cung cấp trả lời thế nào. Khi cửa hàng không còn nhà cung cấp nào, việc này kết thúc sau lần gọi cuối hơn hai giờ một chút. Khi có thể đã có hóa đơn, người mua và ngày ghi trên hóa đơn giữ nguyên như đã gửi.

Sau khi đổi nhà cung cấp, tài khoản hoặc môi trường, tài liệu chuyển sang `Unclear` ngay. Khi đó chỉ quyết định khi đã qua 130 phút kể từ lúc đổi, vì nhà cung cấp cũ có thể vẫn đang xử lý yêu cầu cuối.

Hãy hỏi nhà cung cấp theo mã phiếu, cũng là tên của tài liệu. Sau đó kế toán hoặc quản trị viên làm một trong hai việc:

- **Chưa có hóa đơn.** Ghi vào `resend_reason` vì sao biết chắc điều đó rồi lưu; trong cùng lần lưu có thể sửa người mua và ngày ghi trên hóa đơn. Hóa đơn được gửi lại. Nếu đã có hóa đơn thì không làm việc này, vì phiếu sẽ có hai hóa đơn. Khi yêu cầu mới bị từ chối, tài liệu trở lại `Unclear` chứ không phải `Refused`, vì yêu cầu đầu tiên vẫn có thể đã tạo hóa đơn. Khi đó plugin không tự tìm nữa. Hãy sửa điều được nêu trong `reason` rồi ghi `resend_reason` một lần nữa.
- **Đã có hóa đơn.** Nhập hóa đơn đó như dưới đây.

### Hóa đơn lập trên trang của nhà cung cấp

Kế toán hoặc quản trị viên nhập `record_series`, `record_number` và `record_reason` vào `PosInvoice` rồi lưu. Từ đó phiếu được coi là đã có hóa đơn, và hệ thống không bao giờ gửi gì cho phiếu này nữa. Nếu nhập nhầm, hãy nhập lại cả ba giá trị. Mỗi số chỉ nhập được cho một phiếu. Nếu hóa đơn mang ngày khác ngày bán, hãy nhập ngày đó vào `invoice_date` trong cùng lần lưu; ngày này có thể là bất kỳ ngày nào từ ngày bán đến hôm nay. Phiếu trả của phiếu bán đó cũng không gửi được từ đây, vì nhà cung cấp không tìm thấy hóa đơn gốc theo mã tham chiếu của hệ thống. Hãy điều chỉnh hóa đơn trên trang của nhà cung cấp, rồi nhập cả hóa đơn điều chỉnh.

**Không thể gỡ bỏ một hóa đơn đã nhập cho nhầm phiếu.** Phiếu đó được coi là đã có hóa đơn, và hệ thống không gửi gì cho phiếu đó nữa. Kế toán làm như sau:

1. Kiểm tra trên trang của nhà cung cấp xem phiếu bị nhập nhầm đã có hóa đơn riêng chưa. Nếu chưa có, hãy lập ở đó.
2. Nhập hóa đơn riêng đó vào `PosInvoice` của phiếu bị nhập nhầm, nhập lại cả ba giá trị. Khi đó số cũ dùng lại được.
3. Nhập hóa đơn đầu tiên vào `PosInvoice` của đúng phiếu của nó.

Ai đã quyết định gì, khi nào và vì sao được giữ trong `releases`. Quản lý cửa hàng và tác tử AI không làm được các việc này.

## Dùng loại hóa đơn nào

Việt Nam có hóa đơn khởi tạo từ máy tính tiền và hóa đơn điện tử thông thường có mã của cơ quan thuế. Các trang công khai của SePay chỉ mô tả hóa đơn thông thường có mã và không nhắc đến loại kia.

- **Lý do dùng được hóa đơn thông thường:** theo cách chúng tôi đọc Nghị định 254/2026 vào ngày 25 tháng 12 năm 2026, người bán đã đăng ký hóa đơn điện tử thông thường không bắt buộc đăng ký thêm hóa đơn từ máy tính tiền. Chúng tôi không tìm thấy nhóm quán cà phê hay cửa hàng ăn uống nhỏ nào bị cấm dùng loại này.
- **Điểm bất lợi:** người bán chỉ đăng ký hóa đơn từ máy tính tiền phải thay đổi đăng ký trước. Mỗi hóa đơn thông thường cần chữ ký số. Mã do cơ quan thuế cấp, nên khi mất kết nối thì chưa có hóa đơn hoàn chỉnh.

Đây là cách hiểu của chúng tôi, không phải lời tư vấn. Trước khi dùng plugin, hãy hỏi kế toán xem cửa hàng đã đăng ký loại nào.

## Những gì còn thiếu

- Cửa hàng chưa tự nhập được thông tin đăng nhập.
- Chưa thay thế được hóa đơn đã phát hành mà có sai sót. Hãy làm việc này trên trang của nhà cung cấp. SePay không điều chỉnh hóa đơn đã bị thay thế, nên phiếu trả sau đó của phiếu bán này cũng phải lập trên trang của SePay rồi nhập vào đây.
- Ngoài việc ghi ngày khác, mỗi phiếu cần con người xem xét phải được xử lý riêng.
- Tài liệu của SePay không cho biết một yêu cầu thất bại vì hết hạn mức được diễn đạt thế nào. Plugin hỏi hạn mức trước khi gửi, và chỉ nhận ra trường hợp này khi câu trả lời có các từ tương ứng và hạn mức đã hết. Các trường hợp khác chuyển sang `Unclear`.
- Khi SePay chưa có địa điểm kinh doanh nào, hóa đơn không ghi cửa hàng. Theo cách chúng tôi đọc quy định cho hộ kinh doanh, hộ có nhiều cửa hàng phải ghi địa chỉ. Hãy hỏi kế toán.
- Không có cảnh báo khi hóa đơn phải chờ hoặc cần kiểm tra. Phải có người xem các danh sách.
- Chưa theo dõi việc cơ quan thuế xử lý hóa đơn sau khi đã tiếp nhận.
- Dòng không có thuế suất được gửi là không chịu thuế. Đây là giả định mà kế toán phải xác nhận.
- Phiếu có từ trước tính năng này không có hóa đơn, và phiếu trả của chúng cũng không lập hóa đơn được.
