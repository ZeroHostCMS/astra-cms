# Benchmark lõi plugin tiers: đo thật, lỗi tìm ra, giới hạn khi lên production

Tài liệu này dành cho người quyết định đưa Astra lên production và cho kỹ sư vận hành nó. Nó đo phần lõi mới: ba tier
plugin, đường phát hành (duyệt, canary theo pod, tự rollback), luật giá là dữ liệu (Drools) và định giá xếp tầng.
Mọi con số từ mục 1 đến mục 6 là kết quả đo ngày 27/11/2026 trên code của repository này. Mục 7 đo điểm bán hàng
(POS), ngày 26/12/2026. Kết quả thô và script để đo lại nằm
trong [`scripts/bench/plugin-tiers/`](../scripts/bench/plugin-tiers/). Cách lõi hoạt động được mô tả trong
[plugin-tiers.md](plugin-tiers.md). Phần lưu trữ DocType và trần của cơ sở dữ liệu có benchmark riêng:
[benchmark-doctype-jsonb-the-right-way.md](benchmark-doctype-jsonb-the-right-way.md).

## Tóm tắt

**Kết luận: sau các sửa đổi trong đợt này, lõi đã sẵn sàng cho production, với ba giới hạn đã đo được nêu ở cuối mục
này.** Benchmark không chỉ ghi số mà còn tìm ra năm lỗi thật, mà bộ test và các video demo trước đó đều không bắt được
vì chúng gửi request tuần tự, từng cái một. Lỗi nặng nhất làm **treo hẳn một pod** chỉ sau vài giây có tải đồng thời.
Cả năm lỗi đã được sửa, có test hồi quy và được đo lại (mục 4).

Kết quả chính trên một laptop (Apple M1 Pro 10 nhân), cụm k3d với 2 pod kernel, PostgreSQL, Redis, Keycloak, Seata:

| Câu hỏi | Kết quả đo |
| --- | --- |
| Hệ thống chịu được bao nhiêu đơn? | **160 đơn/giây, 0 lỗi** (320 request/giây, mỗi đơn gồm tạo đơn có định giá xếp tầng và submit có sổ cái, vận đơn, Seata). Ở 200 đơn/giây vẫn 0 lỗi nhưng laptop đã bão hoà. |
| Đổi luật giá, thay plugin, rolling update có làm rơi request không? | **0 lỗi trên 1.690 đơn** trong lúc lần lượt phát hành rule set mới, hai bản plugin hãng vận chuyển, một bản lỗi, và restart cả hai pod. |
| Bản plugin lỗi bị chặn nhanh đến đâu? | Tự rollback **6,1 giây** sau khi duyệt, chỉ trên pod canary; pod kia không bao giờ chạy nó. Đơn bị bản lỗi làm hỏng được đặt lại bằng bản tốt. |
| Một bản mới lên toàn cụm mất bao lâu? | Rule set 6,0 s; plugin Tier 1 khoảng 6 s (canary 1 pod rồi 2 pod). Rolling restart 2 pod: 15,4 s. |
| Hot-swap có rò bộ nhớ không? | 300 lần nạp và gỡ plugin liên tiếp: **0 class loader bị rò**, Metaspace tăng 0,38 MB, số class tăng 2. |
| Mỗi tier tốn bao nhiêu? | Một lần gọi: Tier 0 0,04 µs, Tier 1 5,3 µs, Tier 2 (Wasm) 10,7 µs (p50). Định giá đủ ba tầng: 0,4 ms một đơn, trong đó phần lớn là plugin giá riêng của khách. |

Ba giới hạn cần biết khi lên production (chi tiết ở mục 5):

1. **Đơn của cùng một khách đi tuần tự** qua dòng hạn mức tín dụng của khách đó (Seata AT). Mỗi khách tối đa khoảng
   **60 đơn/giây**; quá mức đó đơn xếp hàng và vài đơn lỗi, nhưng hệ thống không còn treo.
2. **Deadline tính theo thời gian thực.** Một lần GC pause (đo được tới 40 ms) hoặc một đối tác chậm kết nối TCP có thể
   làm một lần gọi vượt deadline. Deadline của luật giá đã nâng lên 200 ms, còn deadline của plugin phải chừa chỗ cho
   độ trễ thật của đối tác.
3. **Trần trên laptop là trần dưới.** Mọi thành phần chạy chung 10 nhân CPU. Trên máy chủ thật, kernel scale ngang bằng
   cách thêm pod, nhưng giới hạn số 1 vẫn giữ nguyên dù có bao nhiêu pod.

## 1. Đo cái gì, trên máy nào

| | Phần A: trong JVM | Phần B: trên cụm |
| --- | --- | --- |
| Đo | Chi phí từng tier, từng tầng giá, hot-swap, rò bộ nhớ, tốc độ chặn plugin xấu | Đơn/giây qua HTTP thật, rollout dưới tải, job nền đặt chỗ hãng vận chuyển |
| Công cụ | `PluginTiersBench` (JUnit, chạy đúng code của server: Drools với `standard-tariff.drl`, Chicory với module Wasm thật, Tier 1 host với jar biên dịch thật) | k6 1.6.1, tốc độ đến cố định (constant arrival rate), token Keycloak thật |
| Máy | Apple M1 Pro 10 nhân, 32 GB, JDK 25.0.2, heap 2 GB; cụm k3d dừng trong lúc đo | Cùng máy; Docker Desktop 10 CPU, 16 GB; k3d 1 server + 1 agent |
| Cấu hình | Mặc định của server (Wasm 16 trang, trần 200 ms) | 2 pod kernel (request 250m CPU, limit 2 GiB RAM), pool 20 kết nối app + 10 BMS mỗi pod, Seata bật |
| Kết quả thô | [`results/m1pro-10c-32g-jvm-20261127/jvm.md`](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-jvm-20261127/jvm.md) | các thư mục `m1pro-10c-32g-k3d-*` cạnh đó |

Mỗi đơn trong phần B là hai request, đúng như một đơn thật của app Astra Express:

- `POST /api/doc/CustomerOrder`: kiểm tra khách, **định giá xếp tầng** (luật Drools, PricingRule Wasm, plugin giá riêng
  của khách nếu có), lưu đơn.
- `POST /api/doc/CustomerOrder/{name}/submit`: một giao dịch toàn cục Seata gồm trừ hạn mức tín dụng (AT), giữ suất lấy
  hàng (TCC trên Redis), tạo vận đơn, ghi sổ cái.

Vùng, dịch vụ, cân nặng và COD được chọn ngẫu nhiên. Suất lấy hàng 200/ngày (giới hạn nghiệp vụ của bản demo) được
script giữ mở trong lúc đo, vì benchmark đo nền tảng chứ không đo giới hạn nghiệp vụ.

## 2. Phần A: trong JVM

### 2.1 Định giá một đơn, từng tầng

| Đường đi | p50 | p99 | p99,9 | Đơn/giây, 1 luồng | Đơn/giây, 10 luồng |
| --- | ---: | ---: | ---: | ---: | ---: |
| Bảng cước hard code (trước đây) | 0,50 µs | 1,58 µs | 4,75 µs | 1.720.690 | 11.584.041 |
| Bảng cước thành dòng giá (dự phòng khi luật lỗi) | 0,08 µs | 0,21 µs | 0,42 µs | 11.676.249 | 12.737.666 |
| Luật Drools `standard-tariff.drl` | 11,0 µs | 33,5 µs | 89,8 µs | 72.687 | 200.466 |
| Luật + PricingRule (Wasm thay dòng cước nền) | 19,9 µs | 45,7 µs | 77,4 µs | 45.587 | 102.140 |
| Luật + PricingRule + plugin giá riêng của khách (Wasm) | 400 µs | 594 µs | 1.319 µs | 2.491 | 17.079 |

Cách đọc: chuyển bảng cước từ code sang luật Drools làm mỗi đơn tốn thêm khoảng 11 µs. Đổi lại, BA sửa giá trên Desk mà
không cần build lại. Tầng đắt nhất là plugin giá riêng của khách, khoảng 0,4 ms mỗi đơn: nó chạy trong interpreter
Chicory, với một instance mới mỗi lần gọi và phải phân tích các dòng giá dạng văn bản. 17.000 đơn/giây trên 10 nhân vẫn
dư rất xa so với trần HTTP ở phần B. Muốn nhanh hơn thì dùng trình biên dịch Wasm sang bytecode của Chicory; README đã
ghi rõ hiện tại là interpreter.

### 2.2 Chi phí một lần gọi theo tier (cùng một việc rất nhỏ)

| Tier | p50 | p99 | Lần gọi/giây, 10 luồng |
| --- | ---: | ---: | ---: |
| Tier 0: gọi trực tiếp, biên dịch vào image | 0,04 µs | 0,08 µs | 17.417.200 |
| Tier 1: class loader riêng, bulkhead, deadline | 5,33 µs | 14,8 µs | 298.626 |
| Tier 2: sandbox Wasm (module đã cache) | 10,7 µs | 32,1 µs | 252.628 |

Tier 1 tốn khoảng 5 µs vì mỗi lần gọi chuyển sang một virtual thread để có thể ngắt khi quá deadline. Mục tiêu thiết kế
trong README là "dispatch dưới 1 µs" và chỉ tính riêng `MethodHandle`; con số đo ở đây gồm cả bulkhead và deadline.

### 2.3 Tier 1 dưới tải: 200 người gọi đồng thời, mỗi lần chờ 2 ms (như một lần gọi đối tác)

| Đường đi | Lần gọi/giây | p50 | p99 | Lỗi |
| --- | ---: | ---: | ---: | ---: |
| Tier 0 gọi trực tiếp (cùng 2 ms chờ) | 65.462 | 2,95 ms | 7,62 ms | 0 |
| Plugin Tier 1 (bulkhead 200 suất) | 62.627 | 2,93 ms | 8,28 ms | 0 |

Khi công việc thật là chờ mạng, lớp cô lập của Tier 1 gần như không tốn gì: thông lượng chỉ kém 4 %.

### 2.4 Hot-swap 300 phiên bản liên tiếp

| Chỉ số | Giá trị |
| --- | ---: |
| Nạp phiên bản mới và phục vụ lần gọi đầu, p50 / p99 | 0,26 ms / 0,98 ms |
| Chờ phiên bản cũ xong việc rồi gỡ, p50 / p99 | 0,05 ms / 0,18 ms |
| Class loader còn bị giữ sau GC | **0 / 300** |
| Metaspace trước và sau | 50,0 MB và 50,4 MB (+0,38 MB) |
| Số class đã nạp trước và sau | 9.375 và 9.377 (+2) |

### 2.5 Phát hành một thay đổi

| Bước | Thời gian |
| --- | ---: |
| Kiểm tra rule set bằng danh sách cho phép (5 luật) | 0,06 ms |
| Biên dịch và làm nóng rule set, lần đầu trong JVM | 43 ms |
| Biên dịch và làm nóng rule set, các lần sau | 29 ms |
| Plugin giá Wasm (7,8 KB): lần gọi đầu, gồm phân tích module | 8,8 ms |
| Kiểm tra jar Tier 1 khi lưu (chỉ đọc manifest, không chạy code) | 0,43 ms |

### 2.6 Plugin xấu: host chặn nhanh đến đâu

| Lỗi | Ngân sách | Người gọi nhận trả lời sau | Kết quả |
| --- | ---: | ---: | --- |
| Wasm lặp vô hạn (`runaway.wasm`) | 50 ms | 60,3 ms (p50 của 20 lần) | `timeout`, giữ giá tầng trước |
| Plugin Tier 1 treo khi gọi đối tác | 50 ms | 51,4 ms | `timeout`, vận đơn chờ thử lại |
| Plugin Tier 1 lỗi mọi lần gọi | ngắt mạch 50 % / 30 s | 0,006 ms sau khi mạch mở (sau 10 lỗi) | `open`, trả lỗi ngay |
| Rule set giấu vòng lặp `while` (mẫu tấn công đã review) | chặn trước khi biên dịch | 0,39 ms | từ chối khi lưu, không gì được chạy |

Sandbox Wasm dừng vòng lặp vô hạn sau khoảng 60 ms với deadline 50 ms, vì interpreter chỉ kiểm tra tín hiệu ngắt theo
chu kỳ.

## 3. Phần B: trên cụm

### 3.1 Thông lượng đơn hàng

Đơn trải trên 40 khách
([kết quả](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-40customers-20261127/capacity.md),
[160 và 200](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-40customers-hi-20261127/capacity.md)):

| Tốc độ đặt | Đơn thành công | Lỗi | Bỏ lượt | Request/giây | Tạo đơn p50 / p99 | Submit p50 / p99 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 40/s | 2.401 | 0 | 0 | 80 | 4,4 / 14,8 ms | 14,1 / 33,8 ms |
| 80/s | 4.801 | 0 | 0 | 160 | 4,9 / 16,6 ms | 15,2 / 39,6 ms |
| 120/s | 7.201 | 0 | 0 | 240 | 5,9 / 36,6 ms | 18,6 / 108 ms |
| 160/s | 9.601 | 0 | 0 | 320 | 11,0 / 124 ms | 38,6 / 380 ms |
| 200/s | 11.992 | 0 | 9 | 399 | 19,6 / 146 ms | 80,4 / 476 ms |

Mọi đơn đều là một khách duy nhất (C010)
([kết quả](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-1customer-20261127/capacity.md)):

| Tốc độ đặt | Đơn thành công | Lỗi | Bỏ lượt | Submit p50 / p99 |
| ---: | ---: | ---: | ---: | ---: |
| 20/s | 1.200 | 0 | 0 | 15,2 / 47,4 ms |
| 40/s | 2.401 | 0 | 0 | 15,6 / 84,4 ms |
| 60/s | 3.594 | 0 | 7 | 18,3 / 625 ms |
| 80/s | 4.640 | 5 | 155 | 1.027 / 3.773 ms |

Cách đọc: "bỏ lượt" là những lần k6 không gửi được đơn đúng giờ vì các đơn trước chưa xong, tức hệ thống bắt đầu xếp
hàng. Với nhiều khách, laptop phục vụ 160 đơn/giây mà không lỗi; ở 200 đơn/giây CPU đã bão hoà. Với một khách, trần là
khoảng 60 đơn/giây, vì mọi đơn của khách đó phải lần lượt đi qua cùng một dòng hạn mức tín dụng (mục 5).

### 3.2 Rollout dưới tải

20 đơn/giây chạy liên tục (40 khách) trong khi lần lượt thực hiện bốn thay đổi
([kết quả](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-rollout-20261127/rollout.md)):

| Thay đổi | Trạng thái cuối | Từ lúc duyệt đến trạng thái cuối | Lần gọi | Lỗi | p99 |
| --- | --- | ---: | ---: | ---: | ---: |
| Rule set mới (Tier 0 dữ liệu, nằm trên đường tạo đơn) | Live | 6,0 s | 79 | 0 | 0,57 ms |
| Plugin hãng vận chuyển fastship 1.0.0 (Tier 1) | Live | 6,0 s | 60 | 0 | 91 ms |
| Plugin fastship 1.1.0 (Tier 1) | Live | 5,6 s | 59 | 0 | 82 ms |
| Bản lỗi fastship 1.2.0-bad (Tier 1) | **Tự rollback** | 6,1 s | 49 | 29 | 92 ms |
| Rolling restart cả 2 pod kernel (Tier 0 code) | xong | 15,4 s | | | |

| Lưu lượng trong toàn bộ rollout | Đơn thành công | Lỗi | Bỏ lượt | Tạo đơn p50 / p99 | Submit p50 / p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 20 đơn/giây | 1.690 | **0** | 0 | 7,6 / 72,7 ms | 20,2 / 241 ms |

Sau khi kết thúc, toàn bộ 200 vận đơn gần nhất đều đã được đặt chỗ với fastship 1.1.0, kể cả những vận đơn mà bản lỗi
làm thất bại trên pod canary. Chúng nằm chờ rồi được bản tốt đặt lại ở tick sau.

### 3.3 Job nền đặt chỗ hãng vận chuyển

Đặt chỗ chạy trong job nền, ngoài giao dịch của người dùng
([số đo](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-findings-20261127/booking-job-throughput.txt)):

| | Vận đơn đặt được mỗi giây, cả cụm |
| --- | ---: |
| Trước khi sửa (tuần tự, 25 vận đơn mỗi tick, hai pod tranh cùng 25 vận đơn) | khoảng 9 |
| Sau khi sửa (song song có giới hạn, chia việc theo pod) | **126** |

## 4. Lỗi benchmark tìm ra và đã sửa

Cả năm lỗi đều không lộ ra trong bộ test hay các video demo, vì những nơi đó gửi request tuần tự. Chúng chỉ xuất hiện
khi có tải đồng thời, đúng như production.

| # | Triệu chứng khi đo | Nguyên nhân gốc (đã chứng minh) | Cách sửa | Sau khi sửa |
| --- | --- | --- | --- | --- |
| 1 | Ở 5–10 đơn/giây, một pod **treo hoàn toàn**: 20/20 kết nối app và 10/10 kết nối BMS kẹt "idle in transaction" hơn 6 phút; pod kia cũng kẹt vì chờ khoá dòng do pod này giữ | Thread dump: cả 9 carrier thread của virtual thread đều BLOCKED. Ngay sau khi khởi động, nhiều request cùng lúc biên dịch Drools/MVEL và khởi tạo bộ phân tích undo-log của Seata trên virtual thread. Nạp class đi qua frame native nên **pin** carrier; luồng giữ lock nạp class không còn carrier để chạy tiếp ([bằng chứng](../scripts/bench/plugin-tiers/results/m1pro-10c-32g-k3d-findings-20261127/hang-evidence.txt)) | Drools chạy trên platform thread; mỗi rule set chỉ biên dịch một lần dù nhiều request cùng hỏi; làm nóng Drools, Wasm và Seata trước khi pod báo ready; PostgreSQL tự đóng transaction bỏ dở sau 60 s và nhánh BMS chờ khoá tối đa 5 s (`deploy/db/30-session-timeouts.sql`) | 160 đơn/giây, 0 lỗi; test `RuleEngineConcurrencyTest` (200 lần gọi đầu tiên đồng thời) |
| 2 | Chạy 10 luồng song song, một lần tính giá Drools vượt deadline 50 ms; trong server, đơn đó sẽ **lặng lẽ bị tính theo bảng cước dự phòng**, tức sai giá | GC pause đo được tới 40 ms với heap 2 GB khi tải đầy | Deadline luật giá thành cấu hình `astra.rules.deadline-ms`, mặc định 200 ms. Đây không phải hàng rào an toàn, vì validator đã cấm vòng lặp và có trần 500 luật | 0 lần trượt deadline trong mọi lượt đo |
| 3 | Hàng chờ đặt chỗ tăng không giới hạn ở trên ~10 đơn/giây | Job gọi hãng vận chuyển tuần tự; hai pod cùng đọc đúng 25 vận đơn mới nhất và tranh nhau | `JobBatches`: mỗi tick 200 vận đơn, 16 lần gọi song song mỗi pod, xáo thứ tự; áp dụng cho cả hoá đơn điện tử | 9 lên 126 vận đơn/giây |
| 4 | Canary của plugin đặt chỗ **kẹt mãi ở trạng thái Canary** (8 lần gọi rồi đứng) | Sau sửa đổi số 3, pod tới tick trước claim hết hàng chờ, pod canary không còn việc nên không bao giờ đủ số lần gọi để được nâng cấp | Mỗi pod nhận phần việc của mình theo băm tên tài liệu trên danh sách pod đang sống (`Releases.livePods()`, `JobBatches.share`); việc chờ quá 10 s thì pod nào cũng lấy được | Canary lên Live sau ~6 s; test `JobBatchesTest` |
| 5 | Bản plugin **tốt** bị tự rollback vì timeout 300 ms | Partner sandbox (Python) có hàng đợi accept 5 kết nối và trả lời HTTP/1.0: dưới 16–32 lần gọi đồng thời, kết nối bị bỏ, client chờ kết nối quá deadline | Sandbox: hàng đợi 256, HTTP/1.1 keep-alive, tắt Nagle | 1.280 lần gọi đồng thời, 0 lỗi, p99 85 ms |

Lỗi 5 nằm ở công cụ giả lập đối tác chứ không ở nền tảng. Bài học cho production vẫn còn nguyên: deadline của plugin
tính cả thời gian kết nối TCP tới đối tác thật, nên phải đặt nó theo độ trễ thật của đối tác cộng một khoảng dư.

Cùng đợt này còn sửa các mục mà code review trước đó để lại. Chúng không do benchmark tìm ra nhưng cũng có test:

- Bulkhead và ngắt mạch Tier 1 tách theo tenant.
- Chặn zip-bomb khi đọc jar.
- Pin của khách trỏ vào bản đã rollback thì rơi về pin của tenant.
- Số liệu health không mất khi ghi DB lỗi.
- Mọi thay đổi trạng thái của canary đều có điều kiện.
- Cache bản nháp của luật giá tách khỏi cache luật đang chạy.
- Đối tác trả quá 4 MB bị từ chối.
- Cảnh báo bị từ chối mạng chỉ log một lần cho mỗi origin.
- Partner sandbox idempotent theo mã vận đơn hoặc mã đơn.

## 5. Giới hạn và khuyến nghị cho production

| Giới hạn | Con số đo | Khuyến nghị |
| --- | --- | --- |
| Đơn của cùng một khách tuần tự hoá qua dòng hạn mức tín dụng (Seata AT giữ khoá toàn cục tới khi giao dịch xong) | khoảng 60 đơn/giây cho một khách; 80/giây thì p99 3,8 s và 5 lỗi trên 4.800 | Đủ cho phần lớn khách. Với khách cực lớn (sàn thương mại điện tử đẩy đơn hàng loạt): cấp hạn mức theo khối hoặc chuyển nhánh tín dụng sang TCC. Đây là thay đổi thiết kế, chưa làm trong đợt này. |
| CPU dùng chung trên một máy | 160 đơn/giây trên 10 nhân dùng chung với PostgreSQL, Keycloak, Seata | Kernel không giữ trạng thái: thêm pod để tăng thông lượng, chia `ASTRA_DB_POOL_MAX` theo số pod. Chạy lại `run-cluster.sh` trên phần cứng đích trước khi chốt cấu hình. |
| Deadline tính theo thời gian thực | GC pause tối đa 40 ms; Wasm dừng sau khoảng 60 ms với deadline 50 ms | Giữ `astra.rules.deadline-ms` ≥ 200. Đặt `runtime.timeout` của plugin Tier 1 bằng p99 thật của đối tác cộng khoảng dư. Theo dõi log `standard tariff used`, vì nó nghĩa là có đơn đã bị tính theo bảng cước dự phòng. |
| Plugin giá Wasm của khách chạy bằng interpreter | khoảng 0,4 ms mỗi đơn, 17.000 đơn/giây trên 10 nhân | Chưa phải nút thắt. Khi cần, dùng trình biên dịch Wasm sang bytecode của Chicory. |
| Canary theo pod | với 2 pod, mỗi bước là một nửa cụm | Cụm production nhiều pod thì mỗi bước nhỏ hơn. Job nền đã chia việc theo pod nên canary của slot chạy bằng job cũng nhận đúng phần của nó. |

Cấu hình cần có khi triển khai, ngoài mặc định của repository:

- Chạy `scripts/db-setup.sh` cho cơ sở dữ liệu production để áp `deploy/db/30-session-timeouts.sql`.
- Giữ readiness probe: pod chỉ nhận traffic sau khi đã làm nóng Drools, Wasm và Seata (log `rule engine warmed up`).
- Giữ `preStop` và `maxUnavailable: 0` trong `deploy/k8s/base/astra-server.yaml`. Rolling restart dưới tải đã được đo
  là 0 lỗi với cấu hình này.

## 6. Đo lại trên máy của bạn

```bash
# Phần A: trong JVM, không cần Docker (khoảng 3 phút). Kết quả: results/<nhãn>/jvm.md
scripts/bench/plugin-tiers/run-jvm.sh

# Phần B: trên cụm k3d (make k3d-up && make demo-seed trước)
scripts/bench/plugin-tiers/seed-customers.sh 40                       # 40 khách benchmark, hạn mức 1 tỷ
CUSTOMER=$(seq -f 'C1%02g' 0 39 | paste -sd, -) RATES="40 80 120 160" \
  scripts/bench/plugin-tiers/run-cluster.sh capacity                  # đơn/giây khi trải trên nhiều khách
RATES="20 40 60 80" scripts/bench/plugin-tiers/run-cluster.sh capacity   # một khách (C010): trần của dòng tín dụng
CUSTOMER=$(seq -f 'C1%02g' 0 39 | paste -sd, -) ROLLOUT_RATE=20 \
  scripts/bench/plugin-tiers/run-cluster.sh rollout                   # rollout dưới tải
```

Mỗi lần chạy ghi vào `scripts/bench/plugin-tiers/results/<nhãn>/` các file sau (đặt nhãn bằng `BENCH_LABEL`):

- `machine.txt`: máy, pod, image.
- `capacity.md` hoặc `rollout.md`: bảng Markdown như trên.
- `*.json`: toàn bộ số liệu k6.
- `*.log`: từng request lỗi, kèm pod và nội dung trả về.
- `top.txt`: CPU và RAM của từng pod.

Cách đọc: tốc độ cao nhất mà cột "Lỗi" và "Bỏ lượt" còn bằng 0, và p99 còn trong ngưỡng chấp nhận, là trần của cấu hình
đó. Lỗi 422 "credit limit exceeded" hay "no pickup slot" là kiểm tra nghiệp vụ trả về đúng, không phải lỗi hệ thống.
Khi gặp chúng, nâng hạn mức của khách benchmark hoặc dùng thêm khách.

Lưu ý về độ chính xác:

- Các lượt đo 40 khách ở mục 3.1 chạy trên image trước khi sửa job nền (lỗi 3 và 4). Job nền không nằm trên đường đi
  của request, nhưng nó tạo thêm tải cho PostgreSQL.
- Lượt đo một khách và lượt rollout chạy trên image cuối.
- Phần A chạy với cụm k3d đã dừng.

## 7. Điểm bán hàng (POS)

Phần này trả lời ba câu hỏi: một kho nhận được bao nhiêu phiếu bán mỗi giây, tải bảng giá mất bao lâu, và đóng một ca
nhiều phiếu mất bao lâu. Số liệu đo bằng [`scripts/bench/pos/run.sh`](../scripts/bench/pos/run.sh), dữ liệu là dữ liệu
giả. Kết quả thô nằm trong
[`results/m1pro-10c-32g-20261226`](../scripts/bench/pos/results/m1pro-10c-32g-20261226/report.md).

### 7.1 Máy và cách đo

| | |
| --- | --- |
| Ngày, phiên bản | 26/12/2026, commit `6d26d93` |
| Máy | Apple M1 Pro 10 nhân, 32 GB, macOS 15.8.4; Docker Desktop 10 CPU, 16,7 GB |
| Phần mềm | Server đã đóng gói (`quarkus-run.jar`, không phải dev mode), một tiến trình, JDK 25.0.2; PostgreSQL 16.15 với cấu hình mặc định của image; Redis và Keycloak thật |
| Tải của máy | Load average 1 phút: 8,3 lúc bắt đầu, 11,2 lúc kết thúc, cao nhất 17,4. Swap đã dùng 5,6 GB trên 7,2 GB, trước và sau như nhau. Có 5 container khác đang chạy. |

Máy không rảnh trong lúc đo, và server, cơ sở dữ liệu, Keycloak và chương trình đo dùng chung 10 nhân. Vì vậy đây là số
của một laptop đang có việc khác, không phải trần của phần mềm.

- Mỗi phép đo lặp lại ba lần. Bảng ghi lần đứng giữa, trong ngoặc là lần thấp nhất và lần cao nhất.
- Thời gian tính ở phía máy gửi, trên cùng máy, từ lúc gửi request đến byte cuối của câu trả lời. Mạng của cửa hàng
  chưa được tính.
- Server đã được làm nóng bằng khoảng một phút bán hàng. Những request đầu tiên sau khi khởi động chậm hơn và không được
  đo ở đây.
- Mỗi phiếu là một request, gồm hai dòng: một ly cà phê có công thức (hạt và sữa) và một chai lấy từ kho. Không có
  khuyến mãi, mọi phiếu trả tiền mặt. Script kiểm tra từng phiếu đã được ghi và khớp giá, và sau mỗi lượt kiểm tra số hạt
  cà phê còn lại trong kho đúng bằng số nhập trừ số đã bán.

### 7.2 Bán hàng vào một kho

Mỗi bên gửi là một quầy có ca riêng, gửi phiếu tiếp theo ngay khi có câu trả lời, trong 20 giây. Mọi quầy bán từ cùng một
kho và phiếu nào cũng trừ cùng hai nguyên liệu.

| Số món trong bảng giá | Số quầy gửi cùng lúc | Phiếu/giây | 50 % phiếu xong trong (ms) | 95 % phiếu xong trong (ms) |
| ---: | ---: | ---: | ---: | ---: |
| 30 | 1 | 37,1 (36,2–38,8) | 26,3 (25,1–26,7) | 34,2 (33,3–35,8) |
| 30 | 4 | 138 (135–142) | 28,1 (27,6–28,3) | 36,0 (33,9–37,0) |
| 30 | 8 | 137 (136–138) | 58,3 (58,2–59,1) | 86,6 (85,7–86,8) |
| 300 | 1 | 35,1 (34,7–36,5) | 27,4 (26,3–28,0) | 36,7 (35,7–37,0) |
| 300 | 4 | 135 (130–136) | 28,6 (28,5–29,0) | 37,9 (35,9–38,0) |
| 300 | 8 | 135 (132–138) | 59,4 (58,3–61,0) | 83,3 (81,5–85,1) |

Từ 4 lên 8 quầy, số phiếu mỗi giây không tăng nữa mà mỗi phiếu lâu gấp đôi. Điều này phù hợp với thiết kế: các phiếu trừ
cùng một mặt hàng trong cùng một kho phải chờ nhau ở dòng tồn kho của mặt hàng đó. Lượt đo này không tách riêng thời gian
chờ, nên chưa chứng minh đó là nguyên nhân duy nhất. Bảng giá 300 món thay vì 30 món làm mỗi phiếu lâu hơn khoảng 1 ms.

### 7.3 Tải bảng giá

Máy tính tiền hỏi phiên bản bảng giá, và chỉ tải cả bảng khi phiên bản khác bản nó đang có. Mỗi lần lặp gồm 20 lần hỏi,
20 lần tải và 10 lần đổi giá; bảng ghi thời gian mà 50 % số lần không vượt quá, tính bằng ms.

| Số món | Kích thước | Hỏi khi giá không đổi | Tải cả bảng | Lập bảng mới sau khi đổi một giá |
| ---: | ---: | ---: | ---: | ---: |
| 30 | 3,6 KB | 4,3 (4,2–4,4) | 2,1 (2,0–2,2) | 6,3 (6,0–7,2) |
| 300 | 29,9 KB | 8,8 (7,2–9,8) | 3,1 (2,6–3,8) | 11,2 (9,2–13,0) |

Lần chậm nhất trong mọi lần là 138 ms, khi lập bảng mới 300 món. Server gửi bảng giá không nén, kể cả khi máy khách nhận
gzip. Bảng giá thật có tên món dài hơn, nhiều nhóm tuỳ chọn hoặc khuyến mãi sẽ lớn hơn.

### 7.4 Đóng ca

| Số phiếu trong ca | Lưu số tiền đếm được (ms) | Đóng ca (ms) |
| ---: | ---: | ---: |
| 1.000 | 16,8 (16,7–18,0) | 40,1 (40,0–48,9) |
| 5.000 | 46,2 (45,8–70,4) | 136 (128–145) |

Đóng ca gồm cộng mọi phiếu, so tiền đếm với tiền phải có và ghi sổ cái. Lúc đóng không có phiếu nào khác đang gửi lên.

### 7.5 Đo lại

```bash
scripts/bench/pos/run.sh                                                   # khoảng 10 phút sau khi build
SENDERS="1 4 8 16" SHIFTS="1000" REPEATS=5 scripts/bench/pos/run.sh        # đổi những gì cần đo
```

Script tự khởi động PostgreSQL, Redis, Keycloak và server trên các cổng còn trống, rồi xoá tất cả khi xong. Nó không đụng
tới bản demo đang chạy. Kết quả nằm trong `scripts/bench/pos/results/<nhãn>/`: `machine.txt` (máy, tải, swap, phiên bản),
`report.md` (các bảng) và `raw.json` (từng lần đo).
