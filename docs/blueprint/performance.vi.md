# Hiệu năng: nguyên tắc và mục tiêu

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

* Không dùng reflection trên đường nóng; chuỗi dispatch được dựng một lần cho mỗi rollout.
* Đọc DocType phục vụ từ cache L1/L2 có key theo phiên bản metadata; truy vấn list chạy trên expression index hoặc projection đã materialise và không quét JSONB; báo cáo tổng hợp chạy trên bảng replica qua CDC hoặc trên sổ cái.
* Bulkhead theo app; không tốn chi phí khi rảnh; bỏ qua Seata proxy khi không có XID.
* Cô lập trong tiến trình. Mật độ tenant cao trên mỗi pod là mục tiêu thiết kế và vẫn là **giả thuyết cho đến khi được benchmark** với footprint thật của overlay, cache và ClassLoader.
* Structured concurrency cho fan-out hook; một lỗi sẽ huỷ các nhánh anh em và kích hoạt rollback toàn cục.
* Seata transaction coordinator là thành phần tập trung. Nó được giữ ngoài đường nóng nhờ smart bypass (phần lớn request không bao giờ chạm tới nó) và được **shard theo transaction service group** (theo app hoặc theo shard tenant, mỗi nhóm là một cụm Raft), nên throughput của coordinator tăng theo số nhóm chứ không theo số pod kernel.
* Bộ nhớ của plugin host được cấp ngân sách ở những chỗ JVM cho phép: Metaspace theo từng ClassLoader được theo dõi và giới hạn bởi `keep-previous`; bộ nhớ tuyến tính Wasm là giới hạn cứng cho mỗi instance; **heap JVM theo từng app Tier 1 quan sát được (metric cấp phát theo plugin) nhưng không cưỡng chế được**, thêm một lý do để code không tin cậy thuộc về Tier 2.

Mọi mục tiêu đều được nêu kèm điều kiện đo. Kết quả đo đến nay, kèm bộ đo để chạy lại: [docs/benchmark-doctype-jsonb-the-right-way.md](../benchmark-doctype-jsonb-the-right-way.md) (lưu trữ, toàn hệ thống qua HTTP) và [docs/benchmark.md](../benchmark.md) (plugin tiers, định giá xếp tầng, rollout dưới tải).

| Chỉ số | Điều kiện | Mục tiêu (sẽ kiểm chứng bằng benchmark công khai) |
| --- | --- | --- |
| Lấy DocType theo id | metadata ở L1, document ở L2 hoặc PostgreSQL theo khoá chính | p99 < 2 ms |
| List DocType, 1 triệu dòng mỗi tenant | lọc bằng hoặc khoảng trên tối đa 2 projection có index, không join, trang 50 dòng | p99 < 20 ms |
| Lưu document, một kho | smart bypass, không giao dịch toàn cục, 1 hook | p99 < 15 ms |
| Submit Sales Invoice, giao dịch toàn cục | Seata AT trên PostgreSQL + TCC trên Redis, coordinator Raft cùng region, 2 nhánh | p50 < 40 ms, p99 < 150 ms |
| Hook Tier 1, chỉ dispatch | `MethodHandle` đã bind so với gọi trực tiếp | < 1 µs |
| Hook Tier 1, đầu cuối | dispatch + kiểm tra capability + truyền ngữ cảnh + span audit | < 50 µs |
| Script Tier 2, ấm | module đã compile, lấy từ pool, input nhỏ | p99 < 5 ms |
| Script Tier 2, compile lạnh | Chicory compile Wasm→bytecode, thực hiện lúc warm-up rollout, ngoài đường request | < 500 ms mỗi module |
| Rollout app, lan truyền | announce → mọi pod đã nạp và warm bản mới ở trạng thái standby, 50 pod | < 2 s |
| Rollout app, cutover | trỏ lại dispatch một cách nguyên tử trên một pod | < 10 ms |
| Rollout app, drain | các lời gọi đang chạy hoàn tất trên bản cũ | giới hạn bởi timeout của request |
| Pod kernel sẵn sàng, JVM | Tier 0 được wire lúc build, Flyway no-op, registry ấm | < 5 s |
| Pod kernel sẵn sàng, native | như trên | < 1 s |

Runtime Java 25: virtual thread không bị pin (JEP 491), `ScopedValue` (JEP 506, final), structured concurrency (JEP 505, preview, được cô lập sau một executor nội bộ), Generational ZGC (JEP 490, `-XX:+UseZGC`; `-XX:+ZGenerational` đã lỗi thời). Quarkus 3.27 LTS / 3.31+ hỗ trợ đầy đủ JDK 25; build-time augmentation là thứ làm Tier 0 khả thi.
