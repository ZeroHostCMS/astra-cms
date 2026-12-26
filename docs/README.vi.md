# Tài liệu Astra CMS

<p><a href="README.md">English</a> · <b>Tiếng Việt</b></p>

Hãy bắt đầu từ [README của dự án](../README.vi.md). Trang này liệt kê mọi thứ trong `docs/`, xếp theo việc bạn muốn làm. Bản dễ duyệt hơn nằm ở [docfolk.sagozen.digital/astra-cms](https://docfolk.sagozen.digital/astra-cms/en/overview).

## Hiểu dự án

| Trang | Nội dung |
| --- | --- |
| [Tầm nhìn](vision.vi.md) | Software After Software, vì sao có Astra, và những dự án mà thiết kế học theo |
| [Lập luận thiết kế](explain.md) | Lý do đằng sau từng lựa chọn kiến trúc |
| [Lộ trình](roadmap.vi.md) | Việc đã xong, việc tiếp theo và danh sách phase |
| [Hướng dẫn thương hiệu](brand.md) | Tên gọi, tagline, mô tả, logo và màu sắc (tiếng Anh) |

## Chạy thử và xem demo

| Trang | Nội dung |
| --- | --- |
| [Những gì đang chạy](what-runs-today.vi.md) | Mọi lệnh demo, và từng cơ chế kèm vị trí code hiện thực |
| [Tour](tour.md) | Toàn bộ nền tảng trong một video và một trang, kèm lệnh chạy và giới hạn (tiếng Anh) |
| [Bán hàng tại quầy](pos.vi.md) | Cho chủ quán và người cài đặt: từ quán chưa có gì đến phiếu bán đầu tiên, một ngày ở quầy, bản demo quán cà phê, và các giới hạn |
| [Benchmark DocType JSONB](benchmark-doctype-jsonb-the-right-way.md) | Giới hạn đã đo của mô hình lưu trữ |
| [Benchmark các tầng plugin và điểm bán hàng](benchmark.md) | Chi phí từng tầng, giá nhiều lớp, hot swap, rollout khi đang có tải; số phiếu mỗi giây vào một kho, tải bảng giá, đóng ca |

## Xây dựng trên Astra

| Trang | Nội dung |
| --- | --- |
| [AGENTS.md](../AGENTS.md) | Lệnh build, test và quy tắc của repository cho coding agent (tiếng Anh) |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Cài đặt môi trường, test và quy tắc pull request (tiếng Anh) |
| [Hướng dẫn các tầng plugin](plugin-tiers.md) | Bản đồ code, vòng đời một bản phát hành, cách thêm slot hoặc viết plugin, giới hạn đã biết |
| [Hóa đơn điện tử của phiếu bán hàng](retail-invoices.vi.md) | Thông tin đăng nhập của cửa hàng, chạy thử với sandbox của SePay, phiếu chưa có hóa đơn, những gì còn thiếu |
| [Tích hợp IAM và mobile](iam-mobile-integration.md) | Đăng nhập Keycloak từ app Flutter (tiếng Anh) |
| [Luật giá là dữ liệu](pricing-rules.md) | Luật Drools do BA sửa và bộ kiểm tra theo danh sách cho phép |
| [Build-time và run-time](build-time-run-time.md) | Ba tầng plugin trải từ build-time sang run-time ra sao |
| [Overlay và Wasm](overlay-wasm.md) | Tùy biến theo tenant mà không fork code |
| [Ngôn ngữ, múi giờ và tiền tệ](internationalisation.vi.md) | Thiết lập tenant, mã lỗi, bản dịch, ngày nghiệp vụ, tỷ giá và sổ cái hai loại tiền |
| [Use case 01](use-case-01.md) | Công ty chuyển phát mà bản demo mô phỏng |

## Thiết kế mục tiêu

[Blueprint](blueprint/README.vi.md) mô tả hướng đi của nền tảng: DocType engine, hệ thống plugin, hợp đồng tương thích, đa tenant, tuân thủ, mục tiêu hiệu năng và bề mặt AI. Code mẫu ở đó có thể chưa compile được.

## Chính sách

[Chính sách bảo mật](../SECURITY.md) · [Quy tắc ứng xử](../CODE_OF_CONDUCT.md) · [Giấy phép (MIT)](../LICENSE)
