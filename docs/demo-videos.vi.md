# Video demo

Quay từ bản demo đang chạy: màn hình Desk và output terminal thật. Các video 8 đến 17 và 19 đến 21 kết thúc bằng mục "Nói đúng" ghi rõ phần nào chưa làm. Kịch bản: [docs/demo-video-series.md](demo-video-series.md). Mỗi video có một bài viết chuyên sâu cho developer và tech lead, có code, ví dụ thực tế và hình minh hoạ: [tất cả bài viết](articles/README.vi.md).

<table>
<tr><th colspan="2" align="left">Teaser: Một nền tảng, mọi nghiệp vụ <sub>(1:30)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-0-teaser-vi.mp4"><img src="video-thumbs/video-00.jpg" width="320" alt="Xem teaser: Một nền tảng, mọi nghiệp vụ"></a></td>
<td>Dựng nhanh từ cảnh thật của bản demo: DocType thành Desk, Submit sinh vận đơn và bút toán, overlay theo tenant, sandbox Wasm, MCP che PII, CDC Rust và Seata rollback.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-0-teaser-vi.mp4">▶ Xem video</a></td>
</tr>
</table>

<details>
<summary><b>20 video còn lại</b>: các cơ chế nền tảng, rồi app HRM, STMS và SSO</summary>

<table>
<tr><th colspan="2" align="left">Video 1 · Astra là gì &amp; chạy trong 5 phút <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-1-quickstart-vi.mp4"><img src="video-thumbs/video-01.jpg" width="320" alt="Xem video 1: Astra là gì &amp; chạy trong 5 phút"></a></td>
<td>Kiến trúc kernel + DocType engine + plugin host, rồi dựng cả cụm k3d bằng <code>make k3d-up</code>, nạp dữ liệu qua REST API và đăng nhập Desk.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-1-quickstart-vi.mp4">▶ Xem video</a> · <a href="articles/01-quickstart.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 2 · DocType: từ một file YAML đến API, giao diện và index <sub>(2:38)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-2-doctype-vi.mp4"><img src="video-thumbs/video-02.jpg" width="320" alt="Xem video 2: DocType: từ một file YAML đến API, giao diện và index"></a></td>
<td>Một file YAML sinh ra form, REST API, validation và index biểu thức online; mọi DocType chung một bảng JSONB, không ALTER TABLE.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-2-doctype-vi.mp4">▶ Xem video</a> · <a href="articles/02-doctype.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 3 · Quy tắc nghiệp vụ: hook &amp; validation <sub>(2:53)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-3-hooks-vi.mp4"><img src="video-thumbs/video-03.jpg" width="320" alt="Xem video 3: Quy tắc nghiệp vụ: hook &amp; validation"></a></td>
<td>Phí ship 73.000 ₫ do hook tính, lỗi validation trả về cùng lúc, Link kiểm tra trong tenant; Desk và API gặp cùng một luật.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-3-hooks-vi.mp4">▶ Xem video</a> · <a href="articles/03-hooks.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 4 · Vòng đời chứng từ: Submit, Cancel, Amend <sub>(3:10)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-4-lifecycle-vi.mp4"><img src="video-thumbs/video-04.jpg" width="320" alt="Xem video 4: Vòng đời chứng từ: Submit, Cancel, Amend"></a></td>
<td>Submit sinh vận đơn và bút toán trong một transaction; chứng từ đã duyệt bất biến; hủy ghi bút toán đảo; amend tạo bản sửa đổi.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-4-lifecycle-vi.mp4">▶ Xem video</a> · <a href="articles/04-lifecycle.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 5 · Vận hành: máy trạng thái bưu kiện <sub>(3:00)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-5-ops-vi.mp4"><img src="video-thumbs/video-05.jpg" width="320" alt="Xem video 5: Vận hành: máy trạng thái bưu kiện"></a></td>
<td>Lọc theo trường projected, timeline quét mã, không nhảy cóc trạng thái, lỗi rồi thành công trên cùng form, không hủy được đơn đã giao.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-5-ops-vi.mp4">▶ Xem video</a> · <a href="articles/05-ops.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 6 · CSKH nhìn thấy vận hành <sub>(2:30)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-6-care-vi.mp4"><img src="video-thumbs/video-06.jpg" width="320" alt="Xem video 6: CSKH nhìn thấy vận hành"></a></td>
<td>Ticket tự lên mức High và SLA +24h theo từ khoá; thẻ CARE replica đọc bản sao do worker CDC giữ.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-6-care-vi.mp4">▶ Xem video</a> · <a href="articles/06-care.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 7 · Đa thuê bao <sub>(2:28)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-7-tenants-vi.mp4"><img src="video-thumbs/video-07.jpg" width="320" alt="Xem video 7: Đa thuê bao"></a></td>
<td>Hai công ty trên cùng một server: cùng URL, dữ liệu khác hẳn; Link không vượt tenant, 403/400 khi không rõ tenant, RLS trả 0 dòng.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-7-tenants-vi.mp4">▶ Xem video</a> · <a href="articles/07-tenants.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 8 · Bảo mật fail-closed <sub>(2:02)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-8-failclosed-vi.mp4"><img src="video-thumbs/video-08.jpg" width="320" alt="Xem video 8: Bảo mật fail-closed"></a></td>
<td>Kết nối bằng superuser thì kernel từ chối khởi động, trước cả khi Flyway chạy migration; role ứng dụng NOSUPERUSER NOBYPASSRLS.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-8-failclosed-vi.mp4">▶ Xem video</a> · <a href="articles/08-failclosed.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 9 · Dành cho developer: viết một app Astra <sub>(2:22)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-9-developer-vi.mp4"><img src="video-thumbs/video-09.jpg" width="320" alt="Xem video 9: Dành cho developer: viết một app Astra"></a></td>
<td>App là Java thường + YAML trên astra-spi; dev mode live reload thêm cột mới trong 0,73 s; 44 test tích hợp với PostgreSQL, Seata và Redis thật.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-9-developer-vi.mp4">▶ Xem video</a> · <a href="articles/09-developer.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 10 · Chạy trên Kubernetes <sub>(2:06)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-10-k8s-vi.mp4"><img src="video-thumbs/video-10.jpg" width="320" alt="Xem video 10: Chạy trên Kubernetes"></a></td>
<td>Hai pod kernel ghi song song mà chuỗi số không trùng, không lỗ; rolling restart dưới tải và phần còn thiếu (chưa có drain).<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-10-k8s-vi.mp4">▶ Xem video</a> · <a href="articles/10-k8s.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 11 · Keycloak: một danh tính, role theo tenant, quyền theo DocType <sub>(2:18)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-11-keycloak-vi.mp4"><img src="video-thumbs/video-11.jpg" width="320" alt="Xem video 11: Keycloak: một danh tính, role theo tenant, quyền theo DocType"></a></td>
<td>Đăng nhập PKCE theme Astra, role là nhóm Keycloak, quyền khai báo trên DocType; người lập phiếu chi không tự duyệt được (403).<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-11-keycloak-vi.mp4">▶ Xem video</a> · <a href="articles/11-keycloak.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 12 · Sổ cái append-only <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-12-ledger-vi.mp4"><img src="video-thumbs/video-12.jpg" width="320" alt="Xem video 12: Sổ cái append-only"></a></td>
<td>Bút toán kép đi cùng transaction của chứng từ, hủy là đảo, trigger chặn UPDATE kể cả chủ bảng, phân vùng theo tháng.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-12-ledger-vi.mp4">▶ Xem video</a> · <a href="articles/12-ledger.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 13 · Overlay theo tenant <sub>(2:24)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-13-overlay-vi.mp4"><img src="video-thumbs/video-13.jpg" width="320" alt="Xem video 13: Overlay theo tenant"></a></td>
<td>Hà Nội thêm trường VAT và vùng đảo bằng một file YAML, có hiệu lực ngay; app Express không đổi một dòng.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-13-overlay-vi.mp4">▶ Xem video</a> · <a href="articles/13-overlay.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 14 · Tier 2 Wasm: công thức cước của riêng tenant <sub>(2:20)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-14-wasm-vi.mp4"><img src="video-thumbs/video-14.jpg" width="320" alt="Xem video 14: Tier 2 Wasm: công thức cước của riêng tenant"></a></td>
<td>Khuyến mãi Tết viết bằng Rust (421 byte), bật lên đổi phí 73.000 → 51.000; vòng lặp vô hạn bị dừng ở 50 ms.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-14-wasm-vi.mp4">▶ Xem video</a> · <a href="articles/14-wasm.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 15 · MCP: agent AI dùng Astra bằng quyền của người dùng <sub>(2:24)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-15-mcp-vi.mp4"><img src="video-thumbs/video-15.jpg" width="320" alt="Xem video 15: MCP: agent AI dùng Astra bằng quyền của người dùng"></a></td>
<td>Claude thật gọi tool qua MCP: PII bị che, agent của nhân viên CSKH không tạo được đơn, kế toán hỏi COD trả lời từ sổ cái.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-15-mcp-vi.mp4">▶ Xem video</a> · <a href="articles/15-mcp.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 16 · Rust CDC + Sync-Aware LSN <sub>(2:36)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-16-cdc-vi.mp4"><img src="video-thumbs/video-16.jpg" width="320" alt="Xem video 16: Rust CDC + Sync-Aware LSN"></a></td>
<td>Worker Rust đọc WAL, lệnh ghi trả X-Tx-LSN, đọc replica chưa kịp thì nhận 202 Sync Pending thay vì dữ liệu cũ.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-16-cdc-vi.mp4">▶ Xem video</a> · <a href="articles/16-cdc.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 17 · Seata: một lần submit, ba tài nguyên <sub>(2:26)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-17-seata-vi.mp4"><img src="video-thumbs/video-17.jpg" width="320" alt="Xem video 17: Seata: một lần submit, ba tài nguyên"></a></td>
<td>Nhánh AT trừ hạn mức BMS, nhánh TCC giữ chỗ trên Redis, kernel commit cuối; một nhánh từ chối là tất cả quay lại.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-17-seata-vi.mp4">▶ Xem video</a> · <a href="articles/17-seata.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 19 · HRM: nhân sự và tiền lương <sub>(2:40)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-19-hrm-vi.mp4"><img src="video-thumbs/video-19.jpg" width="320" alt="Xem video 19: HRM: nhân sự và tiền lương"></a></td>
<td>Theo khái niệm Frappe HRMS: chấm công quyết định ngày công, Payroll Entry tính phiếu lương song song, thưởng bưu tá bằng Wasm, một bút toán dồn tích cho cả kỳ, huỷ là đảo; agent AI chỉ thấy tên đã che.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-19-hrm-vi.mp4">▶ Xem video</a> · <a href="articles/19-hrm.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 20 · STMS: điều phối xe với Timefold + AI copilot <sub>(2:58)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-20-stms-vi.mp4"><img src="video-thumbs/video-20.jpg" width="320" alt="Xem video 20: STMS: điều phối xe với Timefold + AI copilot"></a></td>
<td>Timefold xếp tuyến theo tải trọng và khung giờ, giải lại khi xe hỏng, đơn gấp, kẹt xe; copilot nhận lệnh tiếng Việt và gọi tool thật. LLM của copilot là giả lập theo kịch bản demo, ghi rõ trên mọi khung hình.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-20-stms-vi.mp4">▶ Xem video</a> · <a href="articles/20-stms.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 21 · SAML SSO và SCIM <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-21-sso-vi.mp4"><img src="video-thumbs/video-21.jpg" width="320" alt="Xem video 21: SAML SSO và SCIM"></a></td>
<td>Đăng nhập qua IdP SAML có chữ ký, nhóm của IdP thành role của tenant; SCIM 2.0 tạo, đổi nhóm, vô hiệu hoá và xoá user theo từng tenant, token của tenant khác bị chặn.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-21-sso-vi.mp4">▶ Xem video</a> · <a href="articles/21-sso.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22 · Phần mềm tự tiến hoá: plugin Tier 0 · 1 · 2 <sub>(4:33)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-tiers-vi.mp4"><img src="video-thumbs/video-22.jpg" width="320" alt="Xem video 22: Phần mềm tự tiến hoá"></a></td>
<td>Ba lớp trên cụm 2 pod: lõi biên dịch vào image, giá là luật Drools do BA sửa và duyệt như code; plugin hãng vận chuyển và hoá đơn điện tử theo nước thay khi đang chạy, canary theo pod, tự rollback; Wasm Tier 2 do Claude Code viết qua MCP, token AI đề xuất được nhưng không tự duyệt được.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-tiers-vi.mp4">▶ Xem video</a> · clip <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22a-tier0-vi.mp4">Tier 0</a>, <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22b-tier1-vi.mp4">Tier 1</a>, <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22c-tier2-vi.mp4">Tier 2</a> · <a href="articles/22-plugin-tiers.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22 · Định giá xếp tầng <sub>(2:45)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-pricing-vi.mp4"><img src="video-thumbs/video-22-pricing.jpg" width="320" alt="Xem video 22: Định giá xếp tầng"></a></td>
<td>Luật Drools chung, rồi PricingRule theo phân khúc, rồi plugin Wasm riêng của khách chỉ khai phần khác biệt; một đơn của Shop ABC từng dòng, và luật chung đổi thì khách tự kế thừa, không sửa plugin.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-pricing-vi.mp4">▶ Xem video</a> · <a href="articles/22-plugin-tiers.vi.md">Đọc bài viết</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22d · Giá riêng từng khách, đổi trong ngày: quay thật <sub>(4:34)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22d-live-vi.mp4"><img src="video-thumbs/video-22d-live.jpg" width="320" alt="Xem video 22d: Giá riêng từng khách, đổi trong ngày"></a></td>
<td>Quay thật trên cụm k3d 2 pod: BA sửa luật giá Drools trên Desk (luật có <code>System.exit</code> bị chặn khi lưu), admin duyệt, luật lên một pod rồi cả cụm; Claude Code biến phụ lục hợp đồng Shop ABC thành plugin giá Wasm kèm backtest và không tự duyệt được (403); bản lỗi cố ý bị host từ chối và tự rollback, không đơn nào lỗi.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22d-live-vi.mp4">▶ Xem video</a> · <a href="articles/22-plugin-tiers.vi.md">Đọc bài viết</a></td>
</tr>
</table>

</details>
