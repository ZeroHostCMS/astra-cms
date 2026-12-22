# Thay đổi liên tục mà không phá vỡ: hợp đồng tương thích

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

## 1. SPI là ABI

* App chỉ phụ thuộc vào `astra-spi`. Extension point mang mức trưởng thành `alpha` / `beta` / `stable`.
* **Chính sách deprecation:** một phần tử `stable` bị deprecate vẫn hoạt động ít nhất **12 tháng hoặc 3 minor release**, kèm cảnh báo có cấu trúc chỉ rõ phần thay thế.
* **Kernel N chạy được app build cho SPI N-1** thông qua compatibility shim.
* **Conformance suite:** golden app từ mọi phiên bản SPI còn được hỗ trợ, cộng với mọi overlay tenant đã đăng ký, chạy trong CI. Thay đổi nào làm hỏng một trong số đó thì không được ship.

## 2. Các phiên bản cùng tồn tại; tenant tự ghim

* N phiên bản app chạy song song; bản cũ được giữ lại cho đến khi không còn tenant nào ghim và không còn lời gọi nào đang xử lý.
* Ghim theo tenant cho phiên bản app và phiên bản API. Nâng cấp một tenant không ảnh hưởng tới tenant khác.
* API sinh ra được đánh phiên bản theo ngày và phục vụ song song.

## 3. Dữ liệu tiến hóa không cần khóa

| Dữ liệu | Cơ chế | DDL trong production | Rollback |
| --- | --- | --- | --- |
| Field DocType, overlay | Zero-DDL JSONB; schema version với upcaster khi đọc, ghi lại dần khi ghi; projection online | Không bao giờ cho field | Tức thì |
| Ledger | Expand / contract do CI cưỡng chế; dòng append-only không bao giờ bị ghi lại | Additive, online | Phiên bản trước đọc được schema đã expand |
| Data patch | Idempotent, có phiên bản, chạy theo từng tenant khi rollout, resume được | n/a | Patch bù trừ |
| Event | `schemaVersion` trên mọi event; consumer khai báo khoảng phiên bản; upcaster | n/a | Consumer cũ vẫn chạy |
| Cache | Key gồm phiên bản app và schema; invalidate toàn cụm | n/a | Không đọc dữ liệu stale giữa các phiên bản |

## 4. Ma trận không downtime

| Thay đổi | Cơ chế | Downtime | Thời gian rollback |
| --- | --- | --- | --- |
| App Tier 1 / Tier 2, overlay, server script | Hot-swap, canary, drain | 0 | Vài giây, toàn cụm, tự động |
| App Tier 0 | Image mới, rolling update dưới PodDisruptionBudget, drain các global transaction | 0 | Vài phút |
| Field, form, quyền, workflow của DocType | Phiên bản metadata, zero-DDL | 0 | Tức thì |
| Schema ledger | Expand / contract | 0 | App bản trước vẫn chạy |
| Prompt, model, policy của agent | Artifact có phiên bản, đi cùng đường rollout | 0 | Vài giây |
| Kernel minor / major | Rolling với shim SPI N-1 / blue-green, tenant chuyển dần bằng cách ghim | 0 | Vài phút / chuyển traffic về |
| PostgreSQL / Redis / Seata TC | HA tiêu chuẩn; kernel retry với TCC idempotent | 0 cho đọc, failover dưới một giây cho ghi | n/a |

## 5. Thay đổi quan sát được

Mỗi rollout là một event được gắn với metric. **DORA metric theo từng app** (tần suất deploy, lead time, tỷ lệ thay đổi gây lỗi, thời gian khôi phục) có sẵn.
