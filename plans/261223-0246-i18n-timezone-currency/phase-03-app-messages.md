---
phase: 3
title: "Phase 3: Thông báo của các app và plugin"
status: done
priority: P2
effort: "1.5d"
dependencies: [2]
---

# Phase 3: Thông báo của các app và plugin

## Overview

App Tier 0 (`express`, `hrm`, `stms`, `cms`) và plugin Tier 1, Tier 2 trả thông báo theo ngôn ngữ của request bằng SPI của phase 2.

## Bối cảnh

- Số chỗ ném lỗi: `hrm` 50, `stms` 48, `express` 25. `Values.java` của `hrm` gom nhiều lỗi kiểu dữ liệu.
- `stms` có `DispatchCopilot` và `MockLlmClient` gắn cứng `Locale VI`: đây là văn bản sinh ra cho người dùng, cũng phải theo ngôn ngữ request.
- Plugin Tier 1 chạy trong `PluginClassLoader` chỉ thấy JDK và `io.astra.spi.*`; plugin Tier 2 là WebAssembly và trả byte.

## Thiết kế

- Mỗi app có `META-INF/astra/i18n/messages.properties` và `messages_vi.properties`, tiền tố mã là id app (`express.`, `hrm.`, `stms.`, `cms.`). `MessageCatalog` đã gộp theo classpath nên Tier 0 không cần gì thêm.
- **Tier 1**: khi nạp jar, `IsolatedJvmHost` đọc các tệp i18n của plugin qua classloader của nó và đăng ký vào danh mục theo `id@version`; gỡ khi unload để không giữ classloader (test rò rỉ hiện có phải tiếp tục xanh). `PluginContext` cấp `Messages` và ngôn ngữ hiện tại. Mã của plugin bắt buộc có tiền tố là id plugin.
- **Tier 2**: sandbox không đổi ABI. Mô-đun Wasm trả mã và tham số (dạng JSON trong kết quả `callBytes` hiện có); host dịch bằng danh mục đi kèm bản phát hành. Mô-đun trả chuỗi tự do thì đi ra nguyên văn với mã `plugin.custom`.
- `DispatchCopilot`: chọn ngôn ngữ từ `RequestLocale`, prompt và câu trả lời mẫu có bản `en` và `vi`.
- Ghi chú sổ cái (`remarks`, ví dụ `"Reversal of ..."`) là dữ liệu đã lưu: ghi theo `default_locale` của tenant, không theo người gọi.

## Files to Create / Modify

- Create: tệp i18n trong `astra-apps/{express,hrm,stms,cms}/src/main/resources/META-INF/astra/i18n/`
- Modify: các hook, job, tool trong `astra-apps/express`, `astra-apps/hrm` (`Values.java`, `PayrollEntryHook.java`, ...), `astra-apps/stms` (`DispatchPlanHook.java`, `copilot/*`)
- Modify: `astra-spi/.../app/PluginContext.java`, `astra-plugin-host/.../jvm/{IsolatedJvmHost,LoadedPlugin,PluginManifest}.java`, phần Wasm trả lỗi
- Modify: `astra-apps/express-integrations/einvoice-vn`, `einvoice-kh` (lỗi như "Vietnamese invoices are in VND")
- Create: `astra-server/src/test/java/io/astra/server/AppMessagesTest.java`; mở rộng test rò rỉ classloader

## Implementation Steps

1. Phân loại lỗi trong ba app như phase 2.
2. Chuyển `express`, rồi `hrm`, rồi `stms`; chạy suite sau mỗi app.
3. Nối danh mục plugin Tier 1 vào vòng đời load/unload.
4. Thêm đường mã-và-tham số cho Tier 2.
5. Mở rộng `MessageCatalogCompletenessTest` cho các app.

## Todo

- [x] `express`
- [x] `hrm`
- [x] `stms` kể cả copilot
- [x] Danh mục plugin Tier 1, gỡ khi unload
- [x] Lỗi có mã từ Tier 2
- [x] Test

Bằng chứng: `AppMessagesTest`, `IsolatedJvmHostTest`, test của các plugin mẫu (`./mvnw -f astra-apps/express-integrations/pom.xml test`).

## Success Criteria

- Lỗi nghiệp vụ của mỗi app trả tiếng Việt với `Accept-Language: vi`.
- Hai phiên bản plugin cùng id có bản dịch khác nhau cùng chạy; sau unload và GC, classloader bản cũ được thu hồi.
- App không import gì ngoài `io.astra.spi.*`.

## Rủi ro

- Danh mục giữ tham chiếu tới `ResourceBundle` của plugin gây rò classloader: đọc thành `Map` thuần lúc load, không giữ bundle.

## Rollback

Từng app độc lập; app chưa chuyển vẫn trả câu tiếng Anh như cũ.
