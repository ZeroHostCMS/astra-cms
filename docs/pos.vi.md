# Bán hàng tại quầy cho quán cà phê và cửa hàng ăn uống nhỏ

<p><a href="pos.md">English</a> · <b>Tiếng Việt</b></p>

Astra có máy bán hàng chạy ngay trong trình duyệt, trên điện thoại, máy tính bảng hoặc máy tính. Máy bán đồ uống có cỡ và topping, nhận tiền mặt và VietQR, mất mạng vẫn bán được, và đếm tiền khi hết ca. Mỗi phiếu bán tự trừ nguyên liệu trong kho, mỗi ca đã đóng được ghi vào sổ cái.

Trang này dành cho chủ quán và người cài đặt. Trang chỉ nói về những gì đang chạy được từ repository này. Astra đang ở giai đoạn pre-release, nên hãy đọc phần [giới hạn](#giới-hạn) trước khi dùng với tiền thật.

> **Hãy hỏi kế toán.** Tài khoản, thuế suất và phương pháp tính thuế trên trang này chỉ là đề xuất, không phải tư vấn thuế. Kế toán của quán phải xác nhận từng mục trước khi bán thật.

- [Dùng thử với quán demo](#dùng-thử-với-quán-demo)
- [Thiết lập quán của bạn](#thiết-lập-quán-của-bạn)
- [Một ngày ở quầy](#một-ngày-ở-quầy)
- [Khi mất mạng](#khi-mất-mạng)
- [Trả hàng](#trả-hàng)
- [Đếm tiền và đóng ca](#đếm-tiền-và-đóng-ca)
- [Khuyến mãi: agent đề xuất, người duyệt](#khuyến-mãi-agent-đề-xuất-người-duyệt)
- [Hóa đơn bán lẻ](#hóa-đơn-bán-lẻ)
- [Giới hạn](#giới-hạn)

## Dùng thử với quán demo

```bash
make k3d-up                               # toàn bộ nền tảng, trên Kubernetes ở máy bạn
make demo-seed                            # dữ liệu demo, chỉ chạy một lần
open http://localhost:8080/pos/           # máy bán hàng
open http://localhost:8080/desk/          # Desk, nơi thiết lập quán
```

`make demo-seed` tạo sẵn một quán cà phê trong tenant `demo-cafe`: hai cửa hàng, mỗi cửa hàng một quầy, 30 món có cỡ, tùy chọn và công thức, hàng có sẵn trong kho, và phiếu bán của 14 ngày qua. Mật khẩu của mọi người là `Astra@123`.

| Người dùng | Vai trò | Làm gì |
| --- | --- | --- |
| `vy` | quản lý cửa hàng | Đăng nhập máy bán hàng trước và chọn quầy cho máy này |
| `bao`, `tam` | thu ngân của cửa hàng CAFE1 (quầy K1) và CAFE2 (quầy K2) | Sau đó mở ca và bán hàng |
| `nga` | kế toán | Tài khoản kế toán, thuế, tài khoản ngân hàng, hóa đơn điện tử |
| `quan` | quản trị viên | Làm được mọi việc ở trên |
| `cafebot` | `release-bot` | Tài khoản của AI agent: chỉ đề xuất, không duyệt được |

Tài khoản ngân hàng của bản demo là giả. Đừng chuyển tiền vào đó. Tenant `saigon-express` có một quán nhỏ hơn, bán ba món và chưa có phiếu nào: quản lý `phuc`, thu ngân `yen`.

### Xem một ngày ở quầy

```bash
make demo-pos                             # HEADED=1 để thấy trình duyệt, PAUSE=0 để không phải bấm Enter
```

Script dùng máy bán hàng thật trong trình duyệt và kiểm tra từng con số trên máy chủ:

1. `vy` gắn trình duyệt với quầy K1, `bao` mở ca.
2. Bán hai phiếu, một phiếu tiền mặt và một phiếu VietQR.
3. Ngắt mạng rồi bán thêm hai phiếu. Có mạng lại, máy chủ có mỗi phiếu đúng một lần.
4. Một công ty mua ba chai nước và cần hóa đơn. `bao` nhập tên và mã số thuế của công ty.
5. Công ty trả lại một chai. `bao` thử nhận và bị từ chối; `vy` nhận trả được.
6. Đếm tiền và đóng ca.
7. Một khuyến mãi được đề xuất bằng tài khoản `cafebot`, sau khi tính lại trên các phiếu bán có sẵn. Máy chủ từ chối cho tài khoản đó duyệt.
8. Khuyến mãi được duyệt bằng tài khoản `vy`, và máy bán hàng tính giá đã giảm.
9. Khuyến mãi bị dừng, và máy bán hàng trở về giá cũ.

**Script làm tất cả những việc này, bằng tài khoản của những người đó. Không có mô hình AI nào chạy, và không có ai quyết định gì:** đề xuất là một lệnh gọi tool viết sẵn, còn phím Enter chỉ để đi tiếp. Muốn một agent thật đề xuất, hãy xem phần [Khuyến mãi](#khuyến-mãi-agent-đề-xuất-người-duyệt).

Cần có Node 22.7 trở lên và `playwright-core` kèm Chromium; script cho biết cách cài. Script lấy quầy K1 khỏi máy đang gắn với quầy đó, nên đừng chạy khi có người đang bán ở quầy hoặc khi máy đó còn phiếu chưa gửi. Nếu quầy K1 còn ca đang mở, script dừng lại và cho biết là ca nào. Bạn chạy lại bao nhiêu lần cũng được.

Trên **Docker Compose**, hãy chạy `make infra-up && make dev` trong một cửa sổ terminal, rồi `make demo-seed` và `make demo-pos` trong cửa sổ khác. Bản demo đã được chạy trên Compose với máy chủ đã đóng gói, chưa chạy với `make dev`, và đã được chạy trên một cụm k3d mới.

### Hóa đơn trong bản demo

**Trên cụm k3d**, phiếu bán cho công ty và phiếu trả đều có hóa đơn thử. Để làm việc này, `make demo-seed` phát hành plugin, lưu và duyệt bằng tài khoản `quan`. Dịch vụ phía sau là một bản mô phỏng trong cụm (`partner-sandbox`), **không phải SePay**, và mọi hóa đơn này chỉ là hóa đơn thử, không có giá trị.

**Trên Docker Compose** không có bản mô phỏng. `make demo-seed` và `make demo-pos` báo điều này, bỏ qua phần hóa đơn và vẫn làm mọi việc khác.

Muốn thử với [sandbox của chính SePay](retail-invoices.vi.md#chạy-thử-một-lần-với-sandbox-của-sepay), hãy dùng một tenant khác, không dùng `demo-cafe`. `make demo-pos` không chạy khi plugin hóa đơn của `demo-cafe` có thể kết nối tới nơi nào khác ngoài bản mô phỏng, vì khi đó các phiếu bán bịa sẽ bị gửi tới đó.

Nếu cụm của bạn có từ trước khi có phần hóa đơn này, hãy chạy lại `make k3d-up`, rồi `make demo-reset` và `make demo-seed`: lệnh nạp dữ liệu không thêm gì vào tenant đã có dữ liệu. Chưa ai thử cách này trên một cụm cũ.

### Những gì không thật trong dữ liệu demo

Phiếu bán của 14 ngày qua là dữ liệu bịa. Máy chủ ghi ca, phiếu, kho và sổ cái của chúng theo **ngày nạp dữ liệu**; chỉ giờ của từng lần bán nằm trong quá khứ. Vì vậy:

- Những gì tính theo ngày kinh doanh, như sổ cái hay việc tính lại khuyến mãi, thấy tất cả các phiếu này vào ngày nạp dữ liệu. Trong ngày đó, tính lại cho "1 ngày" sẽ gồm cả hai tuần. Những ngày sau, số ngày phải đủ để lùi về ngày nạp dữ liệu.
- Khuyến mãi theo giờ hoặc theo thứ dùng giờ của từng lần bán, nên được tính như thật.
- Mỗi ca này bị đánh dấu cần xem lại, vì phiếu bán có giờ sớm hơn lúc mở ca. Script duyệt bản xem lại bằng tài khoản `vy` và ghi đúng lý do đó.
- Trên cụm k3d, các phiếu này cũng có hóa đơn thử, ghi ngày hôm nay. Hóa đơn được lập ở chế độ nền, có thể vẫn tiếp tục sau khi lệnh nạp dữ liệu đã xong.

`CAFE_DAYS=0 make demo-seed` thì không tạo các phiếu bán này. Bước 7 của `make demo-pos` cần chúng. Muốn làm lại từ đầu, hãy chạy `make demo-reset`, lệnh này xóa mọi tenant demo, rồi chạy `make demo-seed`.

## Thiết lập quán của bạn

Cần ba người, hoặc một người dùng ba tài khoản: **chủ quán** (`admin`), **kế toán** (`accountant`) và **quản lý cửa hàng** (`store-manager`). Hãy làm đúng thứ tự dưới đây, vì bước sau cần dữ liệu của bước trước.

Từ bước 2 trở đi, mọi thứ được nhập trong Desk, tại `/desk/`. Các nút trong Desk là tiếng Anh: **New** để mở form mới, **Create** để lưu, **Submit** để duyệt. Tên các ô hiện theo ngôn ngữ của trình duyệt.

### 1. Quán, người làm và vai trò

Người vận hành nền tảng tạo quán và quản trị viên đầu tiên. `$TOKEN` là access token của quản trị viên nền tảng (`platform` trong bản demo).

```bash
BASE=http://localhost:8080
ISSUER=$(curl -s "$BASE/api/iam/config" | jq -r .issuer)
TOKEN=$(curl -s "$ISSUER/protocol/openid-connect/token" -d grant_type=password -d client_id=astra-dev-cli \
  -d scope=openid -d username=platform -d 'password=Astra@123' | jq -r .access_token)

curl -X POST "$BASE/api/iam/tenants" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"id":"quan-nho","name":"Quán Nhỏ","publicSignup":false}'
curl -X POST "$BASE/api/iam/tenants/quan-nho/members" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"username":"chuquan","firstName":"Chủ","lastName":"Quán","email":"chuquan@example.com","role":"admin","temporaryPassword":"Tam-thoi-1"}'
```

Lệnh thứ hai cũng dùng để thêm những người khác, mỗi người một vai trò. Chủ quán gọi được lệnh này bằng token của chính mình. Hiện chưa có màn hình cho việc này. Người mới phải đặt mật khẩu riêng khi đăng nhập lần đầu.

| Vai trò | Ai | Làm gì |
| --- | --- | --- |
| `admin` | Chủ quán | Mọi việc, kể cả thông tin công ty và thiết lập chung |
| `accountant` | Kế toán | Tài khoản kế toán, thuế suất, tài khoản ngân hàng; xem mọi phiếu bán |
| `store-manager` | Quản lý cửa hàng | Thực đơn, kho, quầy, khuyến mãi, trả hàng, đóng ca của bất kỳ ai |
| `cashier` | Thu ngân | Bán trong ca của mình; chỉ xem được phiếu của mình, không xem được giá vốn |
| `release-bot` | AI agent | Đề xuất khuyến mãi và giải thích ca; không duyệt được gì |

Hãy cho mỗi thu ngân một tài khoản riêng, vì tiền trong ca được tính cho người mở ca. Mỗi người có một vai trò trong một quán.

### 2. Công ty (chủ quán)

1. **Tenant Settings**: ngôn ngữ `vi`, múi giờ `Asia/Ho_Chi_Minh`, tiền tệ `VND`. Hãy làm bước này đầu tiên. Nếu bỏ qua, ngày của quán tính theo giờ UTC, tức là ở Việt Nam ngày mới bắt đầu lúc 7 giờ sáng. Tiền tệ không đổi được sau khi sổ cái có bút toán đầu tiên.
2. **Company**: tên pháp lý, mã số thuế, địa chỉ và phương pháp tính thuế. Chọn `Deduction` (khấu trừ) thì phiếu và sổ cái có thuế GTGT. Chọn `Direct` (trực tiếp) thì không có. Hãy hỏi kế toán quán bạn thuộc loại nào.

### 3. Tài khoản kế toán (kế toán)

Tạo các tài khoản trước, rồi tạo hai bản thiết lập dưới đây, đúng thứ tự này. Thiếu một trong hai thì không mở được ca.

| Bản thiết lập | Ô | Tài khoản mà bản demo đề xuất |
| --- | --- | --- |
| **Inventory Accounts** | Hàng tồn kho | 152 |
| | Giá vốn hàng bán | 632 |
| | Tài khoản đối ứng khi nhập kho | 1111 |
| | Chi phí khi xuất kho | 642 |
| | Hàng thiếu và hàng thừa khi kiểm kho | 1381 và 3381 |
| **Pos Accounts** | Tiền mặt, ngân hàng | 1111, 112 |
| | Doanh thu, thuế GTGT phải nộp | 511, 33311 |
| | Tiền thiếu và tiền thừa khi đóng ca | 1381 và 3381 |
| | Chênh lệch lớn nhất thu ngân được đóng ca | 20.000 đồng |

Đây là các số mà `make demo-seed` nhập vào. Chúng chỉ là đề xuất, kế toán của bạn phải xác nhận.

Có thể thêm các **Stock Reason** (lý do nhập xuất kho), ví dụ "Nợ nhà cung cấp" với tài khoản 331. Khi đó người nhập hàng chỉ chọn lý do, không phải chọn tài khoản.

### 4. Tài khoản nhận tiền VietQR (kế toán hoặc chủ quán)

**Pos Bank Account**: mã ngân hàng 6 số (BIN), số tài khoản và chủ tài khoản. Để trống ô cửa hàng thì mọi cửa hàng dùng chung tài khoản này. Hãy kiểm tra cả ba hai lần, vì khách sẽ chuyển tiền vào đây. Máy chủ ghi lại ai đã sửa và sửa lúc nào; quản lý cửa hàng không sửa được.

### 5. Thuế (quản lý cửa hàng hoặc chủ quán; kế toán sửa được)

Mỗi **Tax Category** (loại thuế) có một thuế suất, và có thể ghi trước các thuế suất áp dụng sau, kèm ngày bắt đầu.

> **Trước ngày 1/1/2027.** Theo cách chúng tôi đọc quy định vào ngày 25/12/2026, thuế suất GTGT giảm còn 8% hết hạn vào ngày 31/12/2026, và từ hôm sau là 10%, trừ khi có văn bản mới. Hãy nhập ngay bây giờ: thuế suất `8`, và trong phần *Thuế suất áp dụng sau* nhập ngày bắt đầu `2027-01-01` với thuế suất `10`. Sau đó cho mỗi máy bán hàng nối mạng một lần để tải bảng giá mới. Từ lúc đó máy tự đổi thuế suất lúc nửa đêm, kể cả khi mất mạng. Máy nào chưa tải thì vẫn tính 8%. Kế toán phải xác nhận hàng nào chịu thuế suất nào.

Giá bán đã gồm thuế và giữ nguyên khi thuế suất đổi. Muốn thu thêm thì bạn phải tự sửa giá.

### 6. Cửa hàng và kho (quản lý cửa hàng)

1. **Store** (cửa hàng): mã, tên và địa chỉ in trên phiếu.
2. **Warehouse** (kho): nơi để nguyên liệu, ví dụ quầy pha chế. Chọn cửa hàng mà kho thuộc về.

### 7. Đơn vị, món và tùy chọn (quản lý cửa hàng)

1. **UoM** (đơn vị tính): lít, mililít, kilôgam, gam, ly, chai. Đánh dấu *Cho phép số lẻ* cho những gì chia nhỏ được.
2. **Item Group** (nhóm mặt hàng): cà phê, đồ uống khác, nguyên liệu. Mỗi nhóm là một thẻ trên máy bán hàng.
3. **Item** (mặt hàng):
   - Nguyên liệu, ví dụ sữa: chọn *Có theo dõi tồn kho*, đơn vị tồn kho là lít, và trong *Các đơn vị khác* nhập 1 mililít = 0,001.
   - Món pha chế, ví dụ latte: chọn *Có bán*, nhập giá và loại thuế, **không** chọn *Có theo dõi tồn kho*.
   - Hàng bán nguyên như chai nước: chọn cả *Có theo dõi tồn kho* và *Có bán*.
4. **Modifier Group** (nhóm tùy chọn): cỡ, đường, topping. Mỗi lựa chọn có thể làm giá thay đổi. *Mã cỡ trong công thức* quyết định dùng công thức của cỡ nào, còn *Ảnh hưởng đến nguyên liệu* cho biết, ví dụ, "ít sữa" chỉ dùng một nửa.

Mã đã đặt thì không đổi được, vì phiếu cũ còn dùng. Không bán món nào nữa thì bỏ dấu *Đang dùng*.

### 8. Công thức và hàng có sẵn (quản lý cửa hàng)

1. **Recipe** (công thức): một ly cần những gì, ví dụ 18 g cà phê và 200 ml sữa. Cỡ nào tốn nhiều hơn thì tạo thêm công thức cho cỡ đó. Bấm **Submit**, vì bản nháp chưa được dùng.
2. **Stock Entry** loại *Nhập kho*: số hàng đang có, kèm giá của một đơn vị. Bấm **Submit**. Nếu quán tính thuế theo phương pháp khấu trừ, hãy nhập giá chưa có thuế.

Món chưa có công thức vẫn bán được, nhưng kho không bị trừ gì. Khi đóng ca, ca cho biết có bao nhiêu phiếu như vậy (*Số phiếu có món không có công thức*). Riêng điều này không làm ca bị đánh dấu cần xem lại, nên quán không dùng công thức sẽ không bị nhắc mỗi ngày. Món chỉ có công thức cho cỡ khác thì vẫn làm ca bị đánh dấu, vì khi đó còn thiếu công thức.

Công thức bị quên hoặc đã bị hủy chỉ thể hiện ở con số này. Nếu quán có công thức cho mọi món, hãy kiểm tra mỗi khi con số khác 0: mở **Pos Sale Cost** trong Desk, nhập ca, chọn *NoRecipe* ở ô *Kiểm tra kho*, bấm **Filter** rồi mở một phiếu. Bảng *Chưa ghi sổ kho* liệt kê mã của các món đó. Sau đó duyệt công thức cho từng món; công thức có hiệu lực từ phiếu bán tiếp theo.

### 9. Quầy (quản lý cửa hàng)

**Pos Register** (quầy thu ngân): tiền tố của số phiếu (`K1` cho ra số `K1-261231-0042`), cửa hàng, kho, và quầy nhận tiền mặt, VietQR hay cả hai. Mỗi quầy gắn với một máy.

Sau đó mở `/pos/` trên máy đó, đăng nhập bằng tài khoản quản lý và chọn quầy. Rồi đăng xuất. Máy đã sẵn sàng cho thu ngân đầu tiên.

### Dành cho người cài đặt

- **HTTPS.** Trình duyệt chỉ cho trang này những gì nó cần khi địa chỉ là `https://` hoặc `localhost`. Mở qua địa chỉ mạng `http://` thì không ai đăng nhập được; máy bán hàng báo điều này ngay khi mở.
- **Địa chỉ.** Client `astra-pos` trong Keycloak ban đầu có các địa chỉ ở `localhost` trong hai danh sách, *Valid redirect URIs* và *Valid post logout redirect URIs*. Ở cả hai, hãy thay chúng bằng địa chỉ của nơi cài đặt, kết thúc bằng `/pos/`. Nếu chỉ sửa danh sách đầu, mọi người đăng nhập được nhưng không đăng xuất được. Làm tương tự với địa chỉ kết thúc bằng `/desk/` cho `astra-desk`.
- **Keycloak đang chạy sẵn** chưa có client `astra-pos`. Lệnh `KC_ADMIN_PASSWORD=… scripts/keycloak-sync-realm.sh https://keycloak-cua-ban` thêm client này, với mật khẩu của người dùng `admin` trong Keycloak. Script cần Keycloak nằm dưới `/auth` ở địa chỉ đó. Script không thêm người dùng hay tenant nào, và giữ các địa chỉ bạn đã đặt. Sau đó hãy đặt địa chỉ của bạn ở `astra-pos` như trên; script nêu tên những client còn địa chỉ ở `localhost`. Đừng dùng `--demo` trên realm có người dùng thật: tùy chọn này thêm người dùng demo có mật khẩu ai cũng biết. Trước phiên bản này script luôn thêm họ: nếu đã chạy, hãy [tìm và xóa](internationalisation.vi.md#người-dùng-demo-do-script-realm-để-lại).
- **Realm trong repository chỉ dành cho demo.** Mật khẩu trong đó ai cũng biết, và client `astra-dev-cli` đổi mật khẩu lấy token. Đừng dùng nó cho quán thật.
- **Màn hình chính.** Hãy thêm máy bán hàng vào màn hình chính của thiết bị, để trình duyệt ít có khả năng xóa dữ liệu hơn. Mục *Tình trạng gửi phiếu* cho biết trình duyệt đã hứa giữ dữ liệu hay chưa.
- **Nâng cấp từ một bản Astra CMS cũ.** Hãy đọc [Nâng cấp hệ thống đang chạy](internationalisation.vi.md#nâng-cấp-hệ-thống-đang-chạy) trước, và sao lưu cơ sở dữ liệu. Quán có từ bản cũ chưa có **Tenant Settings**; hãy tạo như ở [bước 2](#2-công-ty-chủ-quán).

## Một ngày ở quầy

1. **Đăng nhập** bằng tài khoản của mình, và xác nhận đúng là tên mình.
2. **Mở ca**: đếm tiền trong ngăn kéo rồi nhập vào. Bước này cần có mạng.
3. **Bán hàng**: chạm vào món, chọn tùy chọn, rồi *Thêm vào đơn*, hoặc *Thêm và thu tiền* nếu khách chỉ mua một ly.
4. **Thu tiền**:
   - *Tiền mặt*: chạm vào số tiền khách đưa. Máy hiện số tiền thối lại.
   - *VietQR*: đưa mã cho khách quét. **Hãy xem điện thoại nhận tiền của quán**, thấy tiền vào rồi mới bấm *Tôi đã thấy tiền vào*. Máy không biết tiền đã vào chưa, và không có ngân hàng nào báo cho máy.
   - *Chia nhiều cách trả*: một phần tiền mặt, một phần chuyển khoản.
5. **In** phiếu cho khách hoặc phiếu pha chế qua trình duyệt. Phiếu có ghi rõ đây không phải là hóa đơn thuế.

Nếu khách cần hóa đơn có tên, hãy bấm *Khách lấy hóa đơn* trước khi thu tiền rồi nhập thông tin: xem [Hóa đơn bán lẻ](#hóa-đơn-bán-lẻ).

Chỉ người mở ca mới bán được trong ca đó. Giá hoặc khuyến mãi mới đến máy đang có mạng trong vòng 15 phút, khi mở ca, hoặc khi có mạng lại.

## Khi mất mạng

Sau khi đã mở một lần lúc có mạng, máy mở được và bán được khi mất mạng. Phiếu được lưu trên máy trước khi đưa cho khách. Có mạng lại thì máy tự gửi các phiếu, và mỗi phiếu chỉ được tính một lần, dù được gửi nhiều lần.

| Mất mạng vẫn làm được | Phải có mạng |
| --- | --- |
| Bán hàng, đủ giá và khuyến mãi | Đăng nhập |
| Thu tiền mặt, hiện mã VietQR | Mở ca và đóng ca |
| In phiếu | Trả hàng |

Phía trên màn hình có số phiếu đang chờ gửi. Hãy nhớ ba điều:

- **Phiếu chưa gửi chỉ có trên máy đó.** Mất máy, hỏng máy hoặc xóa dữ liệu trình duyệt là mất phiếu.
- **Phiếu chỉ được gửi khi trang đang mở và thu ngân của phiếu đang đăng nhập.** Hãy để trang mở cho đến khi không còn phiếu nào chờ. Nếu thu ngân không quay lại, quản lý gửi thay được.
- **Muốn biết tiền VietQR đã vào chưa, bạn cần một đường mạng khác**, ví dụ điện thoại có 4G. Không có thì hãy thu tiền mặt.

Nếu máy chủ không nhận một phiếu, máy giữ phiếu lại, báo là cần xem, và vẫn gửi tiếp các phiếu khác.

## Trả hàng

Chỉ quản lý cửa hàng hoặc quản trị viên nhận trả hàng được. Cần có mạng và có ca đang mở.

1. Đăng nhập bằng tài khoản quản lý, mở *Phiếu đã bán* và tìm theo số phiếu.
2. Bấm *Trả hàng*, chọn món khách trả và cách trả lại tiền.
3. **Chờ máy báo *Đã lưu phiếu trả hàng* rồi mới đưa tiền cho khách.** Nếu mất kết nối giữa chừng, máy sẽ báo đừng trả tiền.

Hàng đóng gói được nhập lại kho, đồ đã pha chế thì không. Quản lý đổi được điều này cho từng dòng. Dù một phiếu được trả bao nhiêu lần, khách không bao giờ nhận lại nhiều hơn số đã trả. Phiếu trả hàng không hủy được.

## Đếm tiền và đóng ca

1. Gửi hết phiếu. Rồi mở *Đếm tiền và đóng ca*. Máy ngừng bán.
2. Đếm hết tiền mặt trong ngăn kéo, kể cả tiền đầu ca, rồi nhập tổng số.
3. Bấm *Đóng ca*. Đến lúc này máy mới cho biết đáng lẽ phải có bao nhiêu.

**Khi tiền không khớp:**

- Lệch ít, không quá mức trong *Pos Accounts*, thì vẫn đóng được ca, và khoản lệch được ghi là tiền thiếu hoặc tiền thừa.
- Lệch quá mức đó, máy chỉ báo là không khớp, không nói lệch bao nhiêu. Thu ngân được sửa số đếm **một lần**.
- Sau đó quản lý phải đăng nhập, đếm lại và đóng ca. Quản lý đóng được ca dù lệch bao nhiêu.
- Nếu có phiếu bán hoặc phiếu trả sau khi đếm, phải đếm lại.

Ca đã đóng thì không sửa được nữa. Phiếu đến sau đó vẫn được nhận, số phiếu có thêm `-L` ở cuối và được ghi sổ riêng, còn ca được đánh dấu *Cần xem lại*. Quản lý, kế toán hoặc quản trị viên kiểm tra rồi duyệt một **Pos Shift Review** ghi lại điều đã thấy.

Vì vậy có thể có hai phiếu in cùng một số. Hãy so giờ và tổng tiền.

Ca cũng được đánh dấu khi có phiếu chưa được duyệt, khi có hàng đáng lẽ phải trừ kho mà chưa trừ, và trong hai trường hợp sau. Ca và bản xem lại đều cho biết mỗi loại có bao nhiêu phiếu:

- *Số phiếu chưa xác nhận được giá.* Giá khác với bảng giá, máy chủ không kiểm tra được, hoặc máy bán theo thực đơn đã thay đổi trước khi mở ca. Trong danh sách phiếu bán, cột kiểm tra giá cho biết là trường hợp nào.
- *Số phiếu có giờ không khớp.* Đồng hồ của thiết bị sai quá 10 phút, hoặc phiếu ghi giờ bán sớm hơn lúc mở ca quá 10 phút.

Không nhất thiết có ai làm sai: máy mất kết nối lâu hoặc chưa chỉnh đồng hồ cũng gây ra điều này. Một ngày mất kết nối không làm ca bị đánh dấu, kể cả khi thực đơn thay đổi trong ngày. Thực đơn đổi qua đổi lại thì có thể: khi có người sửa thực đơn về lại như trước, ví dụ hết giờ giá buổi tối hoặc món đã hết hàng nên lại bị tắt, phiếu bán theo thực đơn kia mà đến sau đó vẫn bị đánh dấu dù giá đúng. Nếu giá thay đổi theo giờ, hãy dùng khuyến mãi có giờ áp dụng: cách này không làm thực đơn thay đổi. Hãy so các phiếu với thực đơn của ngày hôm đó và hỏi thu ngân.

## Khuyến mãi: agent đề xuất, người duyệt

Quản lý cửa hàng nhập và duyệt **Pos Promotion** trong Desk: giảm theo phần trăm hoặc theo số tiền, mua N tặng M, hoặc giá combo, cho những món, cửa hàng, ngày và giờ đã chọn.

AI agent có thể soạn sẵn khuyến mãi. Agent dùng **tài khoản riêng** với vai trò `release-bot`. Đừng bao giờ đưa cho agent token của quản lý hay chủ quán, vì với token đó nó duyệt được.

```bash
scripts/mcp-claude.sh cafebot demo-cafe       # kết nối Claude Code làm agent của quán demo
```

Kết nối có hiệu lực khoảng một giờ; hết giờ thì chạy lại lệnh. Với quán của bạn, trước tiên hãy đăng nhập Desk một lần bằng tài khoản của agent để đặt mật khẩu. Script lấy mật khẩu đó từ `DEMO_PASSWORD` và cần client `astra-dev-cli`, nên chỉ dùng để thử.

1. Hãy hỏi, ví dụ: "Nếu tháng trước giảm 10% cho latte từ 14 đến 17 giờ thì có lợi không? Hãy đề xuất khuyến mãi đó."
2. Agent tính lại giá các phiếu đã bán với khuyến mãi đó (`pos_promotion_backtest`) và lưu một bản nháp (`pos_promotion_propose`). Bản nháp được đánh dấu là do agent soạn.
3. **Người quyết định.** Hãy xem bản nháp trong Desk. Muốn biết lãi gộp và có bán dưới giá vốn hay không, hãy kết nối bằng tài khoản của chính bạn và chạy `pos_promotion_backtest` cho bản nháp.
4. Bấm **Submit** để duyệt. Sau đó máy bán hàng mới áp dụng. Bấm **Cancel** để dừng sớm.

Cách tính này giả định khách vẫn mua y như cũ. **Đây không phải là dự báo.** Mỗi lần tính nhiều nhất 90 ngày và 10.000 phiếu.

Tài khoản có vai trò `release-bot` mà duyệt thì bị máy chủ từ chối, và không có tool nào duyệt thay cho ai. Agent cũng liệt kê được các dữ kiện của một ca (`pos_shift_explain`), nhưng không nói vì sao thiếu tiền.

Máy chủ cũng từ chối tài khoản này, dù nó được gán thêm vai trò nào, khi nó đổi tài khoản ngân hàng nhận tiền VietQR, đặt giá, đổi các lựa chọn của thực đơn, hủy khuyến mãi, hoặc mở ca, đếm tiền và đóng ca. Vai trò `admin` không có tác dụng với tài khoản này, nên nó cũng không tự tạo được tài khoản thứ hai. Các giới hạn này chỉ có tác dụng khi agent có tài khoản riêng: cầm token của một người thì nó làm được mọi việc người đó làm được.

## Hóa đơn bán lẻ

Phiếu của máy bán hàng không phải là hóa đơn thuế. Hóa đơn điện tử được lập riêng, ở chế độ nền, qua một plugin cho nhà cung cấp **SePay**.

> **Chưa có hóa đơn nào được gửi đến SePay thật.** Plugin được viết theo tài liệu công khai của SePay và mới chỉ kết nối với một bản mô phỏng. Chưa ai xác nhận phần này đáp ứng quy định của pháp luật. Cho đến khi bạn đã [chạy thử với sandbox của SePay](retail-invoices.vi.md#chạy-thử-một-lần-với-sandbox-của-sepay) và kế toán đồng ý, hãy xuất hóa đơn theo cách quán đang làm.

### Quán cần có gì trước

1. **Ý kiến của kế toán** về loại hóa đơn mà quán đã đăng ký. Plugin lập hóa đơn điện tử thông thường, không phải hóa đơn khởi tạo từ máy tính tiền: [dùng loại hóa đơn nào](retail-invoices.vi.md#dùng-loại-hóa-đơn-nào).
2. **Hợp đồng với SePay** về hóa đơn điện tử, cùng client ID và client secret do SePay cấp.
3. **Người cài đặt Astra CMS**, để [nhập các thông tin đăng nhập này](retail-invoices.vi.md#nhập-thông-tin-đăng-nhập-của-cửa-hàng). Bạn chưa tự làm được. Đừng nhập chúng vào Desk.
4. **Một quản trị viên**, để duyệt plugin.

Khi chưa có đủ, quán vẫn bán hàng bình thường. Hóa đơn sẽ chờ, và chưa có hóa đơn nào được phát hành.

### Thu ngân làm gì

Với đa số khách thì không phải làm gì: mỗi phiếu bán và phiếu trả tự có một mục hóa đơn. Với khách muốn có tên hoặc công ty trên hóa đơn, hãy làm **trước khi thu tiền**:

1. Bấm *Khách lấy hóa đơn*.
2. Nhập *Mã số thuế* và *Tên công ty hoặc người mua*, thêm địa chỉ và email nếu khách cung cấp. Khi có mã số thuế công ty, máy bắt buộc nhập tên, vì thiếu tên thì không xuất được hóa đơn.
3. Bấm *Lưu*, rồi thu tiền.

Sau khi bán, không thêm người mua ở máy bán hàng được nữa. Quản lý cửa hàng, kế toán hoặc quản trị viên vẫn sửa được trong Desk, ở mục **Pos Invoice**, miễn là chắc chắn chưa có hóa đơn nào được lập.

Khi hóa đơn thật đã được phát hành, số và mã tra cứu hiện trên phiếu, cả trên màn hình lẫn bản in, khi bạn mở lại phiếu trong *Phiếu đã bán* lúc có mạng. Với hóa đơn từ lần chạy thử với sandbox, màn hình ghi *Hóa đơn thử, không có giá trị pháp lý*, còn bản in không ghi gì về hóa đơn đó. Với mọi trạng thái khác, cả hai đều không nhắc đến hóa đơn điện tử.

### Kế toán làm gì

Mỗi ngày, hãy xem **Pos Invoice** trong Desk trước giờ đóng cửa. Không có ai được báo khi hóa đơn bị kẹt, và SePay chỉ nhận hóa đơn ghi ngày hôm nay. Cột *Trạng thái* cho biết từng hóa đơn đang ở đâu:

| Trạng thái | Việc cần làm |
| --- | --- |
| *Issued* (đã phát hành) | Không cần làm gì, trừ khi có dấu *Kế toán cần kiểm tra*: số tiền hoặc người mua khác với phiếu, hoặc SePay không cho biết. Khi đó hãy so với phiếu trên trang của SePay |
| *Pending* (đang chờ), *Issuing* (đang phát hành) | Thường chỉ cần đợi. Nếu mãi không đổi, *Lý do* cho biết đang chờ gì. Khi một yêu cầu đang được xử lý, không ai gửi lại hoặc nhập hóa đơn được; chậm nhất sau một ngày, trạng thái chuyển thành *Unclear* |
| *Refused* (bị từ chối) | Chưa có hóa đơn. Sửa theo *Lý do* rồi lưu; hóa đơn được gửi lại |
| *Unclear* (chưa rõ) | **Có thể đã có hóa đơn.** Xem bên dưới |
| *Issued (test)* (phát hành thử) | Được lập trong sandbox, không có giá trị |

**Unclear** nghĩa là yêu cầu đã được gửi đi nhưng không biết hóa đơn đã được lập hay chưa. Hệ thống không tự gửi lại, vì khách có thể nhận hai hóa đơn. Hãy tìm trên trang của SePay hoặc hỏi SePay, dùng tên của tài liệu làm mã tham chiếu. Sau đó kế toán hoặc quản trị viên làm một trong hai việc:

- **Đã có hóa đơn:** nhập ký hiệu, số và lý do vào ba ô dành cho hóa đơn *lập nơi khác*, rồi lưu.
- **Chắc chắn chưa có hóa đơn:** ghi vào ô *Gửi lại vì* vì sao bạn biết chắc, rồi lưu. Tìm một lần không thấy thì chưa đủ, vì có thể SePay vẫn đang xử lý. Nếu chưa chắc, đừng gửi lại.

Hãy kiểm tra đúng phiếu trước khi lưu: hóa đơn đã nhập cho nhầm phiếu thì [không gỡ bỏ được](retail-invoices.vi.md#hóa-đơn-lập-trên-trang-của-nhà-cung-cấp).

Trước khi làm lần đầu, hãy đọc [Khi có thể đã có hóa đơn](retail-invoices.vi.md#khi-có-thể-đã-có-hóa-đơn). Với hóa đơn bị lỡ ngày, xem [Ngày khác](retail-invoices.vi.md#ngày-khác); những gì chưa làm được nằm ở [Những gì còn thiếu](retail-invoices.vi.md#những-gì-còn-thiếu).

## Giới hạn

**Bán hàng và tiền**

- Phiếu chưa gửi sẽ mất nếu mất máy hoặc xóa dữ liệu trình duyệt.
- Phiếu chỉ được gửi khi trang đang mở và có người đăng nhập: thu ngân của phiếu, hoặc quản lý gửi thay.
- Không có ngân hàng nào xác nhận tiền VietQR. Thu ngân là người xác nhận đã thấy tiền vào.
- Tiền trả lại cho một đơn chưa bán xong không để lại dấu vết nào, cả trên máy lẫn trên máy chủ. Nếu vì vậy mà tiền của hai ca bị lệch, những người liên quan phải tự giải thích.
- Ca có hơn 20.000 phiếu thì không đóng được.
- Bán một ly có hai tùy chọn, trả tiền mặt, cần 7 lần chạm nếu đi qua đơn hàng, hoặc 6 lần nếu dùng *Thêm và thu tiền*. Bấm *Đơn mới* là thêm một lần nữa.

**Trước năm mới**

- Thuế suất GTGT 10% phải được nhập trước ngày 1/1/2027, và đến lúc đó mọi máy bán hàng phải đã tải bảng giá mới.

**Chưa thử bao giờ**

- Hóa đơn điện tử với SePay thật.
- Safari và iOS, cũng như bất kỳ điện thoại hay máy tính bảng thật nào. Máy bán hàng mới được thử trong Chrome trên máy tính, ở kích thước màn hình của điện thoại và máy tính bảng.
- Máy in phiếu thật.
- Trình đọc màn hình.
- Quét mã VietQR bằng app ngân hàng. Mã được tạo theo định dạng đã công bố, nhưng chưa app ngân hàng nào đọc thử. Hãy thử trước với một số tiền nhỏ.

**Chưa có**

- Đơn mua hàng và công nợ nhà cung cấp, quản lý bàn và tách hóa đơn cho từng khách, tích điểm, đơn từ app giao đồ ăn, két tiền tự mở và cân.
- Quản lý chỉ phụ trách một cửa hàng: hiện quản lý cửa hàng xem được mọi cửa hàng của doanh nghiệp.
- Màn hình để thêm người.

Danh sách đầy đủ, kèm code và test, nằm ở [Những gì đang chạy](what-runs-today.vi.md). Cách chạy test của máy bán hàng nằm trong [CONTRIBUTING.md](../CONTRIBUTING.md#tests) (tiếng Anh).
