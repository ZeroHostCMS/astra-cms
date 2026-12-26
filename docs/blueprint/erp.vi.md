# Hướng tới ERP: Astra ERP trên Astra

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

Astra ERP là bằng chứng cho thấy nền tảng đủ tổng quát. Nó được xây theo đúng cách ERPNext được xây trên Frappe: **mỗi module là một app, mỗi bản ghi là một DocType, mỗi bút toán là một ledger entry**. Astra ERP sao chép *hình dạng* của ERPNext, không sao chép code.

| Module (app) | DocType lõi | Ledger | Ghi chú |
| --- | --- | --- | --- |
| `erp.core` | Company, Fiscal Year, Currency, Exchange Rate, UoM, Address, Contact | | Đa công ty và đa tiền tệ ngay từ bản phát hành đầu tiên |
| `erp.accounts` | Account (cây hệ thống tài khoản), Journal Entry, Payment Entry, Sales Invoice, Purchase Invoice, Tax Template, Cost Center, Period Closing | **GL Entry** | Kế toán kép; bút toán chỉ đảo, không bao giờ sửa; chốt sổ sẽ khoá kỳ |
| `erp.stock` | Item, Warehouse (cây), Stock Entry, Delivery Note, Purchase Receipt, Batch, Serial No, Valuation | **Stock Ledger Entry** | FIFO / bình quân di động, repost lùi ngày chạy dưới dạng job, giữ hàng qua Redis TCC cho luồng flash sale |
| `erp.selling` | Customer, Quotation, Sales Order, Pricing Rule | | Pricing rule là extension point để app khác và tenant hiện thực |
| `erp.buying` | Supplier, RFQ, Purchase Order | | |
| `erp.manufacturing` | BOM, Work Order, Job Card, Routing | | |
| `erp.hr` | Employee, Leave, Attendance, Payroll Entry, Salary Slip | **Payroll Ledger** | |
| `erp.projects` | Project, Task, Timesheet | | |
| `erp.crm` | Lead, Opportunity, Campaign | | |
| `erp.assets` | Asset, Depreciation Schedule | GL qua `erp.accounts` | |

**Phần đang chạy hôm nay** phục vụ [bán hàng tại quầy](../pos.vi.md) và nhỏ hơn bảng trên. Các app có tên `erp-core`, `erp-stock` và `pos`, với DocType khác bảng trên:

| Đích đến | Đang chạy | Chưa có |
| --- | --- | --- |
| `erp.core` | `Company` (mỗi tenant một công ty), `Store`, `Warehouse`, `UoM`, `ItemGroup`, `Item`, `TaxCategory` kèm các thuế suất áp dụng sau, `Customer`, `Account`; `ExchangeRate` nằm trong kernel | Nhiều công ty trong một tenant, năm tài chính, địa chỉ và liên hệ |
| `erp.accounts` | Sổ cái append-only, các app ghi chứng từ cân đối vào đó | Chứng từ kế toán, thanh toán và hóa đơn, chốt sổ |
| `erp.stock` | Sổ kho append-only với giá vốn bình quân, `StockEntry`, `StockCount`, `StockReason`, `InventoryAccounts`, và `Recipe` cho món pha chế | FIFO, lô, số serial, tính lại các ngày trước |
| Không có trong bảng | `pos`: quầy, ca, phiếu bán và phiếu trả, bảng giá, khuyến mãi, và hóa đơn điện tử qua một plugin Tier 1, mới chỉ thử với bản mô phỏng của nhà cung cấp | |

Những tính năng nền tảng mà ERP cần và kernel đã có sẵn:

* **Ghi sổ một Sales Invoice** chạm tới GL Entry (sổ cái), Stock Ledger Entry (sổ kho), công nợ khách hàng, và giữ hàng trong Redis. Tất cả nằm trong một phương thức `@AstraGlobalTransactional`: Postgres qua Seata AT, Redis qua TCC, tất cả hoặc không gì cả.
* **Chốt sổ cuối tháng** trên 50 pod: khoá kỳ là trạng thái DocType, được cưỡng chế bởi lifecycle hook của kernel, không phụ thuộc vào việc code ứng dụng nhớ kiểm tra.
* **Bản địa hoá** (hoá đơn điện tử Việt Nam, VAT, hệ thống tài khoản) được ship như một app Tier 1 với overlay và fixture, ghim theo tenant, nâng cấp độc lập với `erp.accounts`.
* **Phần lõi đa tiền tệ** đã chạy: số tiền có mã ISO 4217, `ExchangeRate`, và bút toán giữ cả số tiền giao dịch lẫn số tiền gốc ([hướng dẫn](../internationalisation.vi.md)). Đánh giá lại số dư ngoại tệ và hạch toán lãi lỗ tỷ giá thuộc về `erp.accounts` và chưa được xây.
* **Agent trong back office:** các yêu cầu như "tạo bút toán cho dòng sao kê ngân hàng này", "giải thích khoản chênh lệch này" chạy dưới dạng `AgentContributor` với MCP tool giới hạn theo role trên DocType, ngân sách và audit.
