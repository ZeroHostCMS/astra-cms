# Cash-register e-invoices for cafés and small food shops in Vietnam

State of the law on **25 December 2026**. Prepared for a conversation with an accountant. This is research, not tax advice.

How to read it:
- Text in *"italic quotation marks"* is copied from the source. I checked each one against the downloaded text by script. Everything marked **Interpretation** is a reading of it, not the law.
- Confidence: **High** = read in the official gazette, or in two full-text copies that agree. **Medium** = read in one full-text copy. **Low** = only reported by others, or the text is silent.
- Short names such as [D254] are linked in section 12.

## 0. What matters first

1. **The rules changed on 1 July 2026.** Decree 254/2026 and Circular 91/2026 replaced Decree 123/2020, Decree 70/2025 and Circular 32/2025. Anything written against the old texts must be checked again.
2. **One sale, one invoice, at the moment of the sale.** The *data* may go to the tax authority at the end of the day. I found no permission for food shops to put the day's sales into one invoice.
3. **A return and a mistake are two different operations.** Returned goods: an *adjustment* invoice with negative amounts. A wrong cash-register invoice: a *replacement* invoice.
4. **The tax method decides the document.** Deduction method: VAT invoice with rate and VAT amount. Direct method, which covers household businesses: sales invoice without VAT.
5. **The 8% rate ends on 31 December 2026.** On 1 January 2027 it is 10% unless a new text appears. Rates need validity dates.
6. **The data format changes too.** Version 2.1.0 is accepted until 31 December 2026, afterwards only 2.1.1.

## 1. Which texts are in force

| Text | Status on 25 Dec 2026 | Confidence |
|---|---|---|
| Decree 123/2020, Decree 70/2025, Art 1 of Decree 41/2022 | Repealed on 1 Jul 2026 by Decree 254/2026, Art 43(2) | High |
| **Decree 254/2026/NĐ-CP** (30 Jun 2026), e-invoices | In force from 1 Jul 2026, Art 43(1). My searches showed no amendment; that is not proof there is none | High |
| Circular 32/2025 | Repealed on 1 Jul 2026 by Circular 91/2026, Art 25(2) | High |
| **Circular 91/2026/TT-BTC** (30 Jun 2026) | In force from 1 Jul 2026. Annexes I to IV are binding, V is for reference | High |
| Circular 78/2021 | Superseded. I did not find which text repealed it; probably Circular 32/2025 | Low |
| **Law on Tax Administration 108/2025/QH15** | In force from 1 Jul 2026; Art 13 and the household e-invoice part of Art 26 from 1 Jan 2026 | Medium |
| Law on Tax Administration 38/2019 | Ended 30 Jun 2026. Its lump-sum tax article (Art 51) ended 31 Dec 2025 | Medium |
| Decree 68/2026 (household businesses), amended by **Decree 141/2026** | In force. Decree 141 raised the threshold from 500 million to 1 billion đồng, from 1 Jan 2026 | Medium |
| Law 09/2026/QH16 | Lets the Government set the household revenue threshold, from 1 Jan 2026 | Medium |
| VAT law 48/2024/QH15 | In force, amended by Laws 90/2025, 149/2025 and 09/2026 | High for the articles used |
| Resolution 204/2025/QH15 and Decree 174/2025 (VAT 8%) | In force until 31 Dec 2026 | High for the dates |
| **Decision 1233/QĐ-CT** (27 Aug 2026), data format | In force; replaces Decision 1306/QĐ-CT | Medium |
| Decree 125/2020 (penalties), amended by 102/2021, 310/2025, 291/2026 | In force; consolidated as 27/2026/VBHN-NĐ-BTC | Medium |
| Law on Personal Data Protection 91/2025/QH15, Decree 356/2025 | In force from 1 Jan 2026 | High for the law |

## 2. Question 1: who must issue

**Companies.** [D254] Art 6(1)(c) names organisations, household and individual businesses that sell directly to consumers, including *"ăn uống; nhà hàng; khách sạn"* and *"bán lẻ"*, as users of cash-register invoices. It states no revenue threshold. Confidence: High.

**Exception.** Same point: sellers already registered for ordinary e-invoices *"thì không bắt buộc đăng ký sử dụng hóa đơn điện tử từ máy tính tiền"*. So a café company may lawfully use ordinary coded invoices. Confidence: High.

**Household businesses.** [D254] Art 6(1)(d): *"Hộ kinh doanh, cá nhân kinh doanh có doanh thu năm trên 01 tỷ đồng"* … *"thì phải áp dụng hóa đơn điện tử có mã của cơ quan thuế, hóa đơn điện tử khởi tạo từ máy tính tiền có kết nối dữ liệu với cơ quan thuế"*. Those below may register voluntarily. Confidence: High. **Interpretation:** the comma means either kind is allowed; the earlier wording of Decree 68/2026 said *"hoặc"* (or).

**When a household crosses the threshold.** [D141], new Art 8(5)(c) of Decree 68: it registers *"trong thời gian 30 ngày kể từ ngày cuối cùng của kỳ tính thuế có doanh thu lũy kế trên 01 tỷ đồng"*. Confidence: Medium.

**What a "cash register" is.** [D254] Art 3(4) covers one device or a system of devices that calculates and stores sales. **Interpretation:** point-of-sale software on a tablet qualifies.

## 3. Question 2: when to issue, when to send

| Topic | Rule | Source | Confidence |
|---|---|---|---|
| Goods | *"thời điểm chuyển giao quyền sở hữu hoặc quyền sử dụng hàng hóa cho người mua, không phân biệt đã thu được tiền hay chưa thu được tiền"* | [D254] Art 9(1) | High |
| Services | *"thời điểm hoàn thành việc cung cấp dịch vụ"*; if money is taken before or during the service, *"thời điểm thu tiền"*, deposits excepted | Art 9(2) | High |
| Several deliveries | *"mỗi lần giao hàng hoặc bàn giao đều phải lập hóa đơn"* | Art 9(3) | High |
| Sending, invoices **with** a code | *"cuối ngày gửi dữ liệu hóa đơn điện tử khởi tạo từ máy tính tiền đến cơ quan thuế"* | Art 15(3) | High; no clock time given |
| Sending, invoices **without** a code | At the latest on the next working day | Art 16(3)(a.3) | High |
| Night sales | A seller without automatic invoicing software may issue *"chậm nhất là ngày làm việc tiếp theo"* | Art 9(5) | High. **Interpretation:** point-of-sale software is automatic, so do not rely on this |

**Several sales in one invoice.** Art 9(4) allows an end-of-day summary for medical facilities and prepaid telecom cards. Food and drink are not named. **Interpretation:** not allowed for cafés. Confidence: Medium, because the text is silent rather than forbidding. Secondary sources agree.

One point stays open. Art 9(4)(r) lets a *company* that supplies services to consumers send a monthly or quarterly table of transactions. Its list ends with "other services" that meet conditions. Food service is not named. Ask the accountant; do not build on it.

**Promotional goods and gifts.** Annex point 5(a.3): *"doanh nghiệp được lập hóa đơn tổng hợp cho các giao dịch phát sinh trong tháng, quý"*, with a detailed list kept. It says "doanh nghiệp" (company), not household. Free items still need an invoice under Art 4(1). Confidence: High.

**Buyer who does not want an invoice.** It is still issued. Art 4(1): *"Khi bán hàng hóa, cung cấp dịch vụ, người bán phải lập hóa đơn điện tử để giao cho người mua"*. Annex point 4(b): without buyer data the invoice shows *"Bán cho người tiêu dùng"*. Confidence: High.

**Sales without an internet connection.** No article deals with a shop's lost connection by name. What exists:
- Art 14(5), force majeure or a risk *"không thuộc nguyên nhân, trách nhiệm chủ quan của người bán"*: *"Trong vòng 03 ngày làm việc kể từ ngày sự cố được khắc phục, người bán được thực hiện việc lập và gửi hóa đơn điện tử tới cơ quan thuế"*. The seller keeps records and proof.
- Art 14(2) to (4) cover failures of the authority and of the provider.
- **Interpretation:** the shop can keep issuing offline, because its own software makes the last 11 digits of the tax code, and send later. Whether an ordinary internet failure counts under Art 14(5) is unclear. Confidence: Low.

## 4. Question 3: required content

[D254] Art 10(4) is a shorter list for cash-register invoices. The Annex adds detail, and the XML format adds technical fields. **The XML is stricter than the decree in places** (payment method, for example).

| Item | Decree | Notes | Confidence |
|---|---|---|---|
| Seller | Art 10(4)(a): *"Tên, địa chỉ, mã số thuế người bán"* | As on the registration certificate | High |
| Store | Annex 3: a household using one tax code for all shops *"phải thể hiện rõ tên, mã, địa chỉ địa điểm kinh doanh trên hóa đơn"* | Three fields: name, code, address | High |
| Buyer | Art 10(4)(b): *"Tên, địa chỉ, mã số thuế/số định danh cá nhân/số điện thoại của người mua theo quy định (nếu người mua yêu cầu)"* | Only if the buyer asks | High |
| Private buyer | Annex 4(b): name, address, personal ID number if supplied; foreigners may use passport or entry document and nationality | Otherwise *"Bán cho người tiêu dùng"*. The exemption from this field names supermarkets, shopping centres and cinemas, not cafés | High |
| Lines | Art 10(4)(c): *"Tên hàng hóa, dịch vụ, đơn giá, số lượng, giá thanh toán"* | Name in Vietnamese and specific. Food sold by portion or set is an exception to the detail | High |
| Unit | Not in Art 10(4). Annex 5(a.2): for services *"không nhất thiết phải có tiêu thức “đơn vị tính”"* | Store and send it when known | High |
| VAT | Art 10(4)(c): only sellers on the deduction method show price before VAT, rate, VAT amount and total with VAT | See question 4 | High |
| Total | Annex 5(d): in figures *"và bằng chữ tiếng Việt"* | Whole đồng in the XML | High |
| Discount | Annex 5(đ): trade discount and promotion must be shown clearly | Line or invoice level | High |
| Time | Art 10(4)(d): *"Thời điểm lập hóa đơn"* | The XML field `NLap` holds only a date | High |
| Code | Art 10(4)(đ): the tax code, or electronic data for finding the invoice | See below | High |
| Delivery to the buyer | Art 10(4): by message or e-mail, *"hoặc cung cấp đường dẫn hoặc mã QR"* | A link or QR on the receipt is enough | High |
| Digital signature | Art 8(9)(b): *"Không bắt buộc có chữ ký số"* | The *transmission message* is still signed | High |

**Invoice number.** Annex 2: up to 8 digits, starting at 1 on 1 January or on first use, continuous within one symbol. If a system cannot do that, numbers must rise over time and *"mỗi số hóa đơn đảm bảo chỉ được lập, sử dụng một lần duy nhất"*. Confidence: High.

**Symbol.** [C91] Annex I: form number (1 VAT invoice, 2 sales invoice), then C or K (with or without code), two-digit year, type letter **M** for cash registers, two letters chosen by the seller. My own example: `2` + `C26MYY`. Confidence: Medium.

**Tax code.** [Q1233] Part I, section IV(3): 23 characters, for example `M2-26-A1B2C-00001234567`.
- `M` + form type, two-digit year, five characters assigned by the authority, then 11 digits: *"là chuỗi 11 số được tự sinh từ phần mềm bán hàng đảm bảo tính duy nhất"*.
- One allocation may serve several registers and shops, as long as each code is unique.
- Confidence: Medium.

**What may be left out:** seller's signature, buyer data if not requested, VAT fields on the direct method, and unit for services.

## 5. Question 4: deduction against direct method

| | Deduction method | Direct method |
|---|---|---|
| Who | Companies with yearly revenue *"từ 01 tỷ đồng trở lên, trừ hộ, cá nhân sản xuất, kinh doanh"*, or by choice ([VAT] Art 11(2)) | Companies below 1 billion, and household businesses ([VAT] Art 12(2)) |
| Document | *"Hóa đơn giá trị gia tăng"*, form 1 ([D254] Art 8(1)) | *"Hóa đơn bán hàng"*, form 2 (Art 8(2)) |
| VAT on it | Rate per line, VAT per rate, total before and after VAT | No rate or amount; the sales XML has no such fields |
| Tax | Output VAT less input VAT | Percentage of revenue: food service **3%**, goods supplied **1%** |

- *"Phân phối, cung cấp hàng hóa: 1%"* and *"Sản xuất, vận tải, dịch vụ có gắn với hàng hóa, xây dựng có bao thầu nguyên vật liệu: 3%"* ([VAT] Art 12(2)(b)). Confidence: High.
- [C69] Annex I, group 3 (3%), point đ: *"Dịch vụ ăn uống"*. Confidence: High for the 2025 text; I did not check for later amendments.
- **Interpretation:** a shop selling packaged goods *and* serving drinks may have both 1% and 3% revenue. The optional XML field `MNNNghe` (industry group per line) carries this. Art 10(5) only encourages it: *"khuyến khích người bán thể hiện thông tin nhóm ngành nghề"*.

## 6. Question 5: returns, mistakes, discounts

All from [C91] Art 10. I compared the two key clauses, 1(c) and 5(c.1), in two full-text copies and they agree. Not compared with a gazette copy.

| Case | What to do | Source | Confidence |
|---|---|---|---|
| Wrong **cash-register invoice** (tax code, goods, amount, rate) | *"thì người bán lập hóa đơn thay thế cho hóa đơn đã lập sai"* | 1(c) | High |
| Only name, address, or total in words wrong | Tell the buyer, send form 04/SS-HĐĐT; *"không phải lập lại hóa đơn"* | 1(a) | Medium. **Interpretation:** 1(a) also applies to cash-register invoices |
| **Goods returned**, all or part, or exchanged with a change in value | *"thì người bán lập hóa đơn điều chỉnh"*, unless both sides agree that the buyer issues the invoice | 5(c.1) | High |
| Volume discount after the sale | On the last or next purchase, or an adjustment invoice with a list | 5(b) | Medium |
| Service paid in advance, then cancelled | Adjustment, as for a return | 5(c.4) | Medium |

Details for software:
- **Reference to the original:** *"Thay thế cho hóa đơn Mẫu số... ký hiệu... số... ngày... tháng... năm"*, or *"Điều chỉnh cho hóa đơn …"* (1(b)). The XML block `TTHDLQuan` holds form, symbol, number, date and a reason code: 5 returned goods, 14 replacement of a wrong cash-register invoice, 4 trade discount.
- **Sign:** *"điều chỉnh tăng (ghi số dương), điều chỉnh giảm (ghi số âm)"* (6(c)).
- **Period:** an adjustment under clause 5 is declared in the period in which it is issued (6(d)).
- **Later corrections** use the same form as the first one (6(a)).
- **Before correcting a mistake:** a written agreement with a business buyer; notice to a private buyer, or on the seller's website (1(b)). For returns, keep the return documents (5(c)).
- **Deadline:** Art 10 gives no number of days.
- **Cancelling:** Art 10 offers no "cancel" for an issued invoice. **Interpretation:** a sale voided after issue needs an adjustment or a replacement, never deletion.

**Disagreement:** one summary of a provider's article says there are two rules for returns on cash-register invoices and advises asking the tax officer. When I read that provider's page, it described adjustment for returns and replacement for mistakes, as above. A press article citing the tax authority says the same. A legal magazine merges clauses 1(c) and 5(c.2), which is misleading.

**Gap:** 5(c.1) speaks of *hàng hóa* (goods). Food service is a service for VAT. A refund for a bad meal is not clearly covered. Ask the accountant.

## 7. Question 6: rates for food and drink

| Item | Until 31 Dec 2026 | From 1 Jan 2027 | Confidence |
|---|---|---|---|
| Food service, soft drinks, most packaged food (deduction) | 8% | 10% | High for the dates; Medium for the item group |
| Beer, wine, spirits and other goods under excise | 10% | 10% | High |
| Unprocessed or simply prepared farm products | 5% | 5% | High; [VAT] Art 9(2)(d) |
| Tap water; **not** bottled water or soft drinks | 5% | 5% | High; Art 9(2)(a) |
| Food service, direct method | 3% less one fifth = 2.4% | 3% | Medium; 2.4% is my arithmetic |

- **Source for the end date:** the National Assembly Office's consolidated law, footnote 5: 8%, except among others *"sản phẩm hàng hóa và dịch vụ chịu thuế tiêu thụ đặc biệt (trừ xăng)"*, *"đến hết ngày 31 tháng 12 năm 2026"*.
- **No extension:** several legal and accounting sites report dispatch 20931/BTC-CST of 22 Dec 2026, in which the Ministry of Finance declines to extend the cut. I did not read the original.
- **Direct method note:** during the cut the invoice carries *"đã giảm…(số tiền) tương ứng 20% mức tỷ lệ phần trăm để tính thuế GTGT theo Nghị quyết 204/2025/QH15"*. Read in a summary of Decree 174/2025. This text must disappear on 1 January.
- **Mixed bills:** someone asked the Ministry on 28 Oct 2026 how to treat a set meal that includes beer. The page I saw showed no answer.

**Excise on sugary drinks.** Not charged today. [EXC] Art 2(1)(l) covers *"Nước giải khát theo Tiêu chuẩn quốc gia (TCVN) có hàm lượng đường trên 5g/100ml"*. The rate is 8% from 1 Jan 2027 and 10% from 1 Jan 2028. Producers, processors and importers pay it, not resellers. Confidence: Medium.
- Decree 360/2025 Art 3(4) ties it to TCVN 12828:2019 and to the sugar *"ghi trên nhãn sản phẩm"* (on the label).
- **Interpretation:** a drink mixed at the counter has no such label, so it is probably outside. I found no official answer. Confidence: Low.
- One summary says sugary soft drinks were excluded from the 8% rate from 1 Jan 2026. I could not confirm this in the decree's annex. From 1 January 2027 the question disappears, since both rates are 10%.

## 8. Question 7: connecting

- **Through a provider** is the normal way. Direct connection is for organisations averaging *"từ 1.000.000 hóa đơn"* a month, or parent and subsidiary groups with central invoice data ([D254] Art 16(3)(b.1)). Confidence: High.
- **Registration** comes before first use (Art 4(3)), with form 01/ĐKTĐ-HĐĐT through the provider. The authority checks the data, including the representative's biometric data, *"Trong thời gian 01 ngày làm việc"* ([C91] Art 6). Confidence: High.
- **Format:** Decision 1233/QĐ-CT, XML version 2.1.1. Version 2.1.0 is accepted *"đến hết ngày 31/12/2026"*. Old-style signatures are accepted to 9 April 2027. Confidence: Medium.
- **Messages:** 206 (cash-register invoices with code), 216 (without code), 303 (notice about a wrong cash-register invoice), 204 (result of the check, with error codes).
- **Preventing a second invoice for one sale:** I found no client reference and no stated rule for duplicates.
  - The message ID is unique per *message*, not per sale. Answers carry it back in `MTDTChieu`, so it links an answer to a message only.
  - Nearest means: the 11-digit part of the tax code, which the seller's software creates, and the invoice number.
  - **Interpretation:** fix both on the sale before the first send and reuse them on every retry. Whether a provider rejects repeats depends on its own API; SePay does (section 10a).
  - A provider's blog describes a real case: the shop's software and the provider's portal each adjusted the same invoice, and the authority's portal showed a negative total.

## 9. Question 8: personal data

| Duty | Source | Meaning for a shop |
|---|---|---|
| Purpose limit: *"Chỉ được thu thập, xử lý dữ liệu cá nhân đúng phạm vi, mục đích cụ thể, rõ ràng"* | [PDP] Art 3(2) | Ask only when the buyer wants an invoice. Do not reuse the data for marketing without consent |
| Limited storage | Art 3(3) | Separate the invoice record from a customer profile |
| Delete when *"Đã hoàn thành mục đích xử lý dữ liệu cá nhân"* | Art 14(1)(b) | Applies to profiles and drafts. Invoices follow the legal storage period |
| Consent, or a legal ground without it | Art 9, Art 19(1) | **Interpretation:** the legal duty to invoice covers the invoice itself. Confirm |
| Contract with the processor | Art 37 | Needed between shop, software supplier and invoice provider |
| Report certain breaches within *"72 giờ"* | Art 23 | Only breaches that may cause the listed kinds of harm |

- Phone, personal ID and passport **numbers** are basic data. An **image** of an ID card is sensitive data (Decree 356/2025 Art 4). Store the number, never a photo. Confidence: Medium.
- Household and micro businesses are exempt from Arts 21, 22 and 33(2), unless among other cases they process data as a service or for many people; Decree 356 sets that at 100,000 people. **Interpretation:** a software supplier does not benefit. Confidence: High for the law, Medium for the number.
- **Storage time:** invoices are kept *"đúng và đủ thời hạn theo quy định của pháp luật kế toán"* ([D254] Art 5(1)(b)). Secondary sources give 10 years for documents used directly for bookkeeping (Decree 174/2016) and at least 5 years for households' accounting papers (Circular 152/2025). Confidence: Low. Assume 10 years until confirmed.

## 10. Question 9: penalties

[PEN]. Amounts are for organisations. Household businesses are fined like individuals, which is half. Confidence: Medium.

| Invoices | Issued at the wrong time, Art 24(2) | Not issued, Art 24(3) |
|---|---|---|
| 1 | 0.5 to 1.5 million đồng | 1 to 2 million |
| 2 to 9 | 2 to 5 million | 2 to 10 million |
| 10 to 19 | 5 to 15 million | 10 to 30 million |
| 20 to 49 | 15 to 30 million | 30 to 50 million |
| 50 to 99 | 30 to 50 million | 60 to 80 million |
| 100 or more | 50 to 70 million | 60 to 80 million |

These are the amounts for ordinary sales. Promotional goods and gifts have lower steps.

- **4 to 8 million**, Art 24(4): numbers out of order; wrong invoice type; required content missing; issuing before the authority accepts the registration; *"Lập hóa đơn điện tử từ máy tính tiền không có kết nối, chuyển dữ liệu điện tử với cơ quan thuế"*.
- **Late data**, Art 30: 1 to 5 working days late 2 to 5 million; 6 to 10 days 5 to 8 million; 11 days or more, or never sent, 10 to 20 million.
- A missing invoice must still be issued afterwards (Art 24(6)).
- Buyers can be rewarded for reporting a seller who does not issue ([D254] Art 41).

## 10a. The chosen provider: SePay eInvoice

Added on 25 December 2026, from public pages only. Nobody contacted SePay, registered or entered data. What a public page does not say may still exist.

### Short answers

1. **Cash-register invoices through SePay: not found.** Its partner Mắt Bão advertises them; SePay's public pages do not mention them. **Ordinary invoices with a code are a lawful alternative**, for companies and for household businesses alike.
2. **SePay looks like a layer on top of Mắt Bão.** Mắt Bão states a contract with the tax authority. I could not confirm SePay on any list.
3. **The shop still needs three things:** a digital signature from Mắt Bão, a registration, and its acceptance by the tax authority.
4. **Yes, for returned goods.** A decreasing adjustment is the right document. Send negative amounts.

### 1. Cash-register invoices, and who may use ordinary ones

**What is public**
- The SePay invoice pages I read (overview, quick start, accounts, create, issue, adjust, replace, errors, sandbox, product page) never say "máy tính tiền". The developer site's text index does not either.
- Its examples use the symbol `C26TSE`. In [C91] Annex I the fourth character shows the kind: *"Chữ T: Áp dụng đối với hóa đơn điện tử do các doanh nghiệp, tổ chức, hộ kinh doanh, cá nhân kinh doanh đăng ký sử dụng với cơ quan thuế"*, and *"Chữ M: Áp dụng đối với hóa đơn điện tử được khởi tạo từ máy tính tiền"*. So the documented invoices are **ordinary invoices with a code**. Confidence: High for the examples, Medium for the whole service.
- Mắt Bão's own site lists *"Hóa đơn điện tử từ Máy tính tiền"*. That does not mean SePay passes it on.

**Who may use ordinary invoices with a code**

| Customer | Ordinary invoice with code? | Basis |
|---|---|---|
| Company, café or shop | Yes, once registered for it | [D254] Art 6(1)(c), second paragraph: sellers registered under (a) or (b) *"thì không bắt buộc đăng ký sử dụng hóa đơn điện tử từ máy tính tiền"* |
| Household above 1 billion đồng | Yes | The same paragraph names households; Art 6(1)(d) lists both kinds |
| Household at or below 1 billion | Yes, by choice | Art 6(1)(d): it may register either kind |
| Seller now registered **only** for cash-register invoices | Not before changing the registration | **Interpretation** of [C91] Art 6(4) |
| Seller whose invoices the tax authority has stopped | No, neither kind | [C91] Art 8 |

I found **no group of cafés or small food shops that is barred** from ordinary invoices with a code. Confidence: High for sellers already registered. **Interpretation:** a *new* shop may choose the ordinary kind first; the text says *"đã đăng ký"* (has registered). A summary of the tax authority's dispatch 4831/CT-CS reads the rule the same way. Ask the accountant to confirm.

**What changes with ordinary invoices**

| Topic | Cash register (M) | Ordinary with code (T) |
|---|---|---|
| Signature on each invoice | Not required | Required: *"ký số trên các hóa đơn đã lập và gửi hóa đơn qua tổ chức cung cấp dịch vụ hóa đơn điện tử để cơ quan thuế cấp mã"* ([D254] Art 12(1)(b)) |
| Tax code | Partly made by the shop's software | Given by the tax authority, invoice by invoice |
| Offline | The invoice can be completed locally | No code, so no finished invoice, until the connection is back |
| Deadline for signing and sending | End of the day | *"chậm nhất là ngày làm việc tiếp theo kể từ thời điểm lập hóa đơn"* (Annex 7) |
| Moment of issue | At the sale | The same; Art 9 makes no difference |
| Mistakes | Replacement only | Adjustment **or** replacement ([C91] Art 10(1)(b)) |
| Returned goods | Adjustment | Adjustment |

In section 11, the 11-digit sequence and the five assigned characters are therefore **not needed** with SePay as documented. The code comes back from the tax authority.

### 2. Is SePay itself on the tax authority's list?

- **What SePay says:** invoices reach the tax authority *"qua nhà cung cấp hóa đơn điện tử đã cấu hình"* (through the configured invoice provider). The API examples show `"provider": "matbao"`. The product page says it supports only the central signature *"của MAT BAO INVOICE"*. **Interpretation:** SePay is a layer on top. Confidence: Medium to High.
- **What Mắt Bão says:** *"Hợp đồng cung cấp dịch vụ truyền nhận và lưu trữ dữ liệu hoá đơn điện tử số 20/2021/HĐDV/TCT-MATBAO được ký ngày 30/11/2021"*. This is its own statement. I did not find proof that the contract still applies under Circular 91/2026.
- **The lists:** Mắt Bão appears in two copies published by competitors: 102 providers (April 2024) and 113 (2025). SePay appears in neither.
- **The official list** is published by the tax authority under [C91] Art 12(3). Search engines point to [this page on gdt.gov.vn](https://www.gdt.gov.vn/wps/portal/!ut/p/z1/tVNLb4JAEP4r9eCR7KDAwtGiUbS0GMtrL2ZZKN3GRawb7M_vkqaHHgQa271MJvkek29nEEEJIhVteEklP1b0oPqUWHt3u3GjTQRgh8EcPN_HUejNAZ4xir8Ay9nKwA8KYCwBPOP-6XHlbnXwpogM4cOVN4M-foQIIqyStXxFaZnLO3asZFHJMZzpXvVt1Tg7j0EyxvJmDLZuWjgzqZZl8KIZtNA1R88c1TqGk00sk9K8Fb0wwWUheI7SoZSaDUbHfcGS7lji1u-HQrBQeftbbFlYn9ie-Q3o-Jo-k1QNia8OuTZQ3PDigsLq-C7Usux-mcGq18G60aFTfrmB_5Wf3Ci_7lt-dZ387XQiM3UC7dp_SJT83Q3UIgyFPRVaAjwQbmb7i6lZin1bDuVo9AkmTOe7/dz/d5/L2dBISEvZ0FBIS9nQSEh/). **The site rejected my requests, so I have not read it.** Please open it in a browser and look for "Mắt Bão" (tax code 0302712571) and "SePay" (0317887567).
- **Interpretation:** a layer need not be listed if a listed organisation supplies the invoice service and the shop is that organisation's registered customer. Who the contract partner is remains a question for SePay.

### 3. Steps left to the shop before the first invoice

| Step | Who acts | Source |
|---|---|---|
| Hold a valid tax code, with owner data that matches the population database | Shop | [C91] Art 6(2)(a) |
| Get a digital signature: only Mắt Bão's central one works; USB tokens and other suppliers do not. Listed at 1,272,000 đồng a year before VAT | Shop signs up; SePay says it guides | SePay product page |
| Buy an invoice package and finish the SePay registration | Shop | Error `REGISTRATION_NOT_COMPLETE` |
| Send the registration form 01/ĐKTĐ-HĐĐT through the provider | Shop is the registrant. Who fills in and sends it is not public | [D254] Art 4(3), [C91] Art 6(1) |
| Confirm the registration when the tax authority asks | Shop | [C91] Art 6(2); the check includes the representative's biometric data |
| Wait for acceptance (form 01/TB-ĐKĐT) | Tax authority | [C91] Art 6(3) |
| Choose tax method, form (1 or 2) and symbol, and list the stores | Shop, with the accountant | Section 5, Annex 3 |
| Agree on personal data processing | Shop, software supplier, SePay, Mắt Bão | Section 9 |

- SePay blocks issuing before acceptance: errors `REGISTRATION_NOT_TAX_APPROVED` and `INVOICE_DATE_BEFORE_TAX_APPROVAL`, and the date field `tax_authority_approved_date`. Issuing before acceptance is also an offence (section 10).
- SePay advertises a full set-up within 24 hours. The tax authority's checks are outside its control.
- Symbols change each year: `C26…` becomes `C27…` on 1 January. SePay rejects a wrong year.

### 4. Returned goods

**Yes.** [C91] Art 10(5)(c.1), for goods returned in whole or in part, or exchanged with a change in value: *"thì người bán lập hóa đơn điều chỉnh"*. It applies to ordinary and cash-register invoices. In SePay this is `POST v1/invoices/adjust` with `adjustment_type` = `decrease`. Confidence: High.

| Point | Law | SePay | What to do |
|---|---|---|---|
| Sign | *"điều chỉnh giảm (ghi số âm)"*, Art 10(6)(c) | Accepts either sign for `decrease` and keeps what was sent | **Always send negative amounts** |
| Exchange for other goods | Adjustment if the value changes | `combined`, with a sign per line | Use it for one document; confirm with the accountant |
| Several returns on one sale | Not limited | Repeated adjustments allowed | Track the quantity still returnable |
| Return **after** the invoice was replaced for a mistake | Still an adjustment, by the wording of 5(c.1) | **Refused:** a replacement invoice can only be replaced again | Open conflict; ask SePay |
| Original not yet accepted | Not addressed | Original must be issued and accepted | Wait for acceptance |
| Buyer is a business | May agree that the buyer issues the return invoice | Outside the shop's API | Let staff choose |
| Reason "returned goods" (code 5) | Exists in the XML format | No such field found | Ask SePay |
| Refund of served food or drink | The clause speaks of goods | | Open, see section 6 |

For ordinary invoices with a **mistake**, both routes are lawful, but the first choice binds all later ones (Art 10(6)(a)); SePay enforces this. **Suggestion:** given the conflict above, prefer adjustment where goods may still come back.

### 5. Other effects on our design

- **Double invoices:** SePay has the client reference that the public format lacks. `reference_code` must be unique; repeating it returns `409 EINVOICE_DOCUMENT_EXISTED`. SePay warns that *"Failed không đồng nghĩa với việc chưa có hóa đơn nào được tạo"*: look the invoice up before trying again. Create the reference yourself and store it before the first call.
- **Date:** the documentation says *"Chỉ hỗ trợ ngày lập là ngày hiện tại"*. A sale made offline before midnight could not be issued the next day with its true date. The error table for creating invoices mentions only *future* dates, so the pages disagree.
- **Store:** SePay sends the store's code and name. Households with several shops must also show the **address** (section 4).
- **Buyer:** `national_id` and `passport_number` exist. I saw no nationality field.
- **Old references:** the pages cite Decrees 123/2020 and 70/2025 and Circular 78/2021, all replaced. Ask whether the service follows the rules in force and format 2.1.1 from 1 January 2027.

### 6. Questions for SePay, ready to copy

> Kính gửi SePay,
>
> Chúng tôi đang tìm hiểu SePay eInvoice API để tích hợp vào phần mềm bán hàng cho quán cà phê và cửa hàng thực phẩm nhỏ (doanh nghiệp và hộ kinh doanh). Nhờ SePay giải đáp giúp:
>
> 1. SePay eInvoice có hỗ trợ hóa đơn điện tử khởi tạo từ máy tính tiền (ký hiệu có chữ M, ví dụ C26M..) không? Nếu có, API có gì khác? Nếu chưa, dự kiến khi nào có?
> 2. Nếu chỉ có hóa đơn điện tử có mã của cơ quan thuế (chữ T), SePay đã có khách hàng là quán ăn, quán cà phê, hộ kinh doanh có doanh thu trên 01 tỷ đồng/năm dùng loại này và được cơ quan thuế chấp nhận chưa?
> 3. SePay có tên trong danh sách tổ chức cung cấp giải pháp hóa đơn điện tử do Cục Thuế công khai không, hay cung cấp dịch vụ thông qua Mắt Bão? Xin gửi đường dẫn đến danh sách. Khách hàng ký hợp đồng dịch vụ hóa đơn với SePay hay với Mắt Bão?
> 4. Ngoài Mắt Bão, SePay còn kết nối với nhà cung cấp nào khác không?
> 5. Hệ thống đã đáp ứng Nghị định 254/2026/NĐ-CP, Thông tư 91/2026/TT-BTC và định dạng dữ liệu 2.1.1 theo Quyết định 1233/QĐ-CT (bắt buộc từ 01/01/2027) chưa?
> 6. Ai lập và gửi tờ khai Mẫu 01/ĐKTĐ-HĐĐT: khách hàng, SePay hay Mắt Bão? Chủ cửa hàng phải tự làm những bước nào, và thường mất bao lâu đến khi cơ quan thuế chấp nhận? Khách hàng đang dùng nhà cung cấp khác thì chuyển sang như thế nào?
> 7. Phần mềm của chúng tôi có thể đăng ký và quản lý nhiều người bán (nhiều mã số thuế) qua API không? Mỗi người bán có tài khoản, token và chữ ký số riêng không?
> 8. Khi khách trả lại hàng, chúng tôi dùng adjustment_type = decrease với số âm. Như vậy có đúng không? Dữ liệu XML có ghi lý do "trả lại hàng hóa" không?
> 9. Hóa đơn đã được thay thế do sai sót, sau đó khách trả lại hàng: API không cho điều chỉnh hóa đơn thay thế. Chúng tôi phải xử lý thế nào?
> 10. Cửa hàng mất mạng qua nửa đêm: có thể gửi hóa đơn với ngày lập là ngày bán hôm trước không? Tài liệu ghi chỉ hỗ trợ ngày hiện tại, nhưng bảng lỗi của API tạo hóa đơn chỉ nêu ngày ở tương lai.
> 11. Khi gửi seller_store_xid, địa chỉ của địa điểm kinh doanh có được ghi trên hóa đơn cùng mã và tên không?
> 12. Với hóa đơn bán hàng (mẫu 2), nội dung "đã giảm… tương ứng 20% mức tỷ lệ phần trăm để tính thuế GTGT theo Nghị quyết 204/2025/QH15" được ghi ở trường nào? Từ 01/01/2027 có cần thay đổi gì không?
> 13. Khi khách không cung cấp thông tin, chúng tôi gửi trường buyer như thế nào để hóa đơn ghi "Bán cho người tiêu dùng"? Có trường quốc tịch cho khách nước ngoài không?
> 14. Khi năm chuyển từ 2026 sang 2027, ký hiệu C27… được tạo tự động hay phải đăng ký? Từ khi nào có thể dùng?
> 15. SePay và Mắt Bão lưu hóa đơn và dữ liệu cá nhân của người mua ở đâu, trong bao lâu? Có mẫu thỏa thuận xử lý dữ liệu cá nhân theo Luật 91/2025/QH15 không?
>
> Trân trọng cảm ơn.

### 7. Sources for this section

- SePay API: [overview](https://developer.sepay.vn/vi/einvoice-api/v1/tong-quan), [create](https://developer.sepay.vn/vi/einvoice-api/v1/xuat-hoa-don-dien-tu), [adjust](https://developer.sepay.vn/vi/einvoice-api/v1/xuat-hoa-don-dieu-chinh), [replace](https://developer.sepay.vn/vi/einvoice-api/v1/xuat-hoa-don-thay-the), [account details](https://developer.sepay.vn/vi/einvoice-api/v1/chi-tiet-tai-khoan), [errors](https://developer.sepay.vn/vi/einvoice-api/v1/xu-ly-loi)
- SePay [product page](https://sepay.vn/sepay-einvoice.html); [Mắt Bão invoice](https://matbao.in/)
- Provider lists, copies on competitors' sites: [102, April 2024](https://www.meinvoice.vn/tin-tuc/22115/nha-cung-cap-phan-mem-hoa-don-dien-tu/), [113, 2025](https://fast.com.vn/nha-cung-cap-hoa-don-dien-tu/)
- Dispatch 4831/CT-CS, [summary](https://man.net.vn/cong-van-so-4831-ct-cs-va-diem-moi-ve-hoa-don-dien-tu)

## 11. What a point-of-sale system has to store and send

R = required, C = required in the stated case, O = optional. "Own" = not demanded by law, but needed to meet it safely. XML names are from [Q1233] Part II.

| Field | Need | Send | XML | Source |
|---|---|---|---|---|
| Seller name, tax code, address | R | yes | `Ten`, `MST`, `DChi` | [D254] 10(4)(a) |
| Tax method, with validity dates | R | decides the form | `KHMSHDon` 1 or 2 | 8(1), 8(2) |
| Store code, name, address | C: household with several shops | yes | `MCHang`, `TCHang` for code and name | Annex 3 |
| Register | Own | no | | |
| Form, symbol | R | yes | `KHMSHDon`, `KHHDon` | [C91] Annex I |
| Invoice number, up to 8 digits | R | yes | `SHDon` | Annex 2 |
| Tax code, 23 characters | C: invoices with code | yes | `MCCQT` | [Q1233] I.IV.3 |
| Five characters assigned by the authority | C: same | inside the code | | same |
| 11-digit sequence, unique per seller allocation | C: same | inside the code | | same |
| Issue date and time with zone | R | date only | `NLap` | 10(4)(d) |
| Sale time and receipt ID | Own | no, or as a custom field | `TTKhac` | |
| Buyer name | O; else "Bán cho người tiêu dùng" | yes | `HVTNMHang`, `Ten` | 10(4)(b), Annex 4(b) |
| Buyer tax code | C: business buyer | yes | `MST` | Annex 4(a) |
| Buyer address | C: business buyer, or if supplied | yes | `DChi` | Annex 4 |
| Buyer personal ID number, 12 digits | O | yes | `CCCDan` | Annex 4(b) |
| Buyer phone | O | yes | `SDThoai` | 10(4)(b) |
| Passport, nationality | O, foreigners | yes | `SHChieu`, `QTNMua` | Annex 4(b) |
| Buyer e-mail | O, for delivery only | no: the two cash-register formats (VAT and sales invoice) have no such field | | 10(4) |
| Line kind (goods, promotion, discount, note) | R | yes | `TChat` | [Q1233] |
| Item name in Vietnamese | R | yes | `THHDVu` | 10(4)(c) |
| Item code | O | yes | `MHHDVu` | [Q1233] |
| Unit | C: if there is one | yes | `DVTinh` | Annex 5(a.2) |
| Quantity, decimal | R | yes | `SLuong` 21,6 | 10(4)(c) |
| Unit price | R | yes | `DGia` 21,6 | 10(4)(c) |
| Line discount, percent and amount | C: if given | yes | `TLCKhau`, `STCKhau` | Annex 5(đ) |
| Line amount | R | yes | `ThTien` | 10(4)(c) |
| VAT rate **code**, with validity dates | C: deduction method | yes | `TSuat` | 10(4)(c) |
| VAT per rate, total before VAT, total VAT | C: deduction method | yes | `TgTCThue`, `TgTThue` | 10(4)(c) |
| Reduction note (direct method) | C: until 31 Dec 2026 | yes | | Decree 174/2025 |
| Industry group per line | O | yes | `MNNNghe` | 10(5) |
| Total to pay, whole đồng, and in words | R | yes | `TgTTTBSo`, `TgTTTBChu` | Annex 5(d) |
| Currency | R | yes | `DVTTe` | [Q1233] |
| **Payment method** | R in the format, not in the decree | yes | `HTTToan` | [Q1233] |
| Provider's tax code | R | yes, by the provider | `MSTTCGP` | [Q1233] |
| Original invoice: form, symbol, number, date | C: adjustment, replacement | yes | `TTHDLQuan` | [C91] 10(1), 10(5) |
| Kind of correction and reason | C: same | yes | `TCHDon`, `LDDCTThe` | [Q1233] |
| Lookup link or QR content | R, for the buyer | on the receipt | | 10(4) |
| Message ID, sent time, result, error code and text | Own | message data | `MTDiep` | [Q1233] |
| The issued invoice itself, unchanged, for the storage period | R | kept | | 5(1) |
| Agreement, notice or return documents | C: corrections | kept, shown on request | | [C91] 10(1)(b), 10(5)(c) |

**States worth keeping:** issued, waiting to send, sent, accepted, rejected; then adjusted or replaced. Issuing and sending are separate steps with separate deadlines.

## 12. Sources

| Name | Text | Link |
|---|---|---|
| [D254] | Decree 254/2026/NĐ-CP, **official gazette** no. 402, 16 Jul 2026 | [page](https://congbao.chinhphu.vn/van-ban/nghi-dinh-so-254-2026-nd-cp-469957.htm), [signed PDF](https://congbaocdn.chinhphu.vn/180507251028987904/2026/7/16/469957-1784171406_v1_1784174327_signed.pdf) |
| [C91] | Circular 91/2026/TT-BTC, full-text copies | [copy 1](https://luatnguyen.vn/van-ban-moi/thong-tu-91-2026-tt-btc-2317.html), [copy 2](https://vbpl.ts24.com.vn/support/solutions/articles/16000239553) |
| [Q1233] | Decision 1233/QĐ-CT, 324 pages | [PDF](https://cdn.thuvienphapluat.vn/phap-luat/2022-2/DTML/290826/Quyet-dinh-1233.pdf) |
| Law 108/2025 | Law on Tax Administration | [text](https://expertis.vn/van-ban/luat-quan-ly-thue-2025-so-108-2025-qh15/) |
| Decree 68/2026 | Household businesses | [text](https://expertis.vn/van-ban/nghi-dinh-68-2026-nd-cp-chinh-sach-thue-va-quan-ly-thue-ho-kinh-doanh-ca-nhan-kinh-doanh/) |
| [D141] | Decree 141/2026 | [text](https://expertis.vn/van-ban/nghi-dinh-141-2026-nd-cp-sua-doi-chinh-sach-thue-ho-ca-nhan-kinh-doanh/) |
| Law 09/2026 | Tax amendments | [text](https://lsu.vn/van-ban/luat-09-2026-qh16-quoc-hoi) |
| [VAT] | VAT law, consolidated 12/VBHN-VPQH, Feb 2026, **government site**. Earlier than Law 09/2026 | [PDF](https://datafiles.chinhphu.vn/cpp/files/vbpq/2026/02/12-vbhn-vpqh.pdf) |
| [C69] | Circular 69/2025/TT-BTC, gazette copy on a university site | [PDF](https://vnuf.edu.vn/wp-content/uploads/2025/09/Thong-tu_69-2025-TT-BTC.pdf) |
| Decree 174/2025 | Summary only | [page](https://einvoice.vn/tin-tuc/toan-van-nghi-dinh-174-2025-nd-cp-quy-dinh-muc-giam-pham-vi-va-doi-tuong-ap-dung-thue-gtgt-theo-nghi-quyet-204-2025-qh15) |
| Dispatch 20931 | Summary only | [page](https://sme.misa.vn/354027/cong-van-20931-btc-cst/) |
| [EXC] | Excise law 66/2025/QH15; Decree 360/2025 | [law](https://expertis.vn/van-ban/luat-thue-tieu-thu-dac-biet-2025-so-66-2025-qh15/), [decree](https://taca.edu.vn/nghi-dinh-so-360-2025-nd-cp/) |
| [PEN] | Consolidated penalties decree 27/2026/VBHN-NĐ-BTC | [text](https://expertis.vn/van-ban/van-ban-hop-nhat-27-2026-vbhn-nd-btc-xu-phat-vi-pham-thue-hoa-don/) |
| [PDP] | Law 91/2025/QH15, **official gazette**; Decree 356/2025 | [law](https://congbaocdn.chinhphu.vn/CongBaoCP/VanBan/2025/6/45578/57730-1-2025971-97291-2025-qh15.pdf), [decree](https://luatnguyen.vn/van-ban-phap-luat/nghi-dinh-356-2025-nd-cp-huong-dan-luat-bao-ve-du-lieu-ca-nhan-2574.html) |
| Returns, secondary | Provider note; press report citing the tax authority; legal magazine | [1](https://asp.misa.vn/tt/kien-thuc/xu-ly-hoa-don-may-tinh-tien-bi-sai/), [2](https://doanhnhan.baophapluat.vn/ho-kinh-doanh-lap-hoa-don-dieu-chinh-khi-khach-doi-tra-hang-theo-thong-tu-91-2026-tt-btc.html), [3](https://lsvn.vn/hoa-don-dien-tu-tu-may-tinh-tien-lap-sai-thi-xu-ly-the-nao-a176099.html) |
| Double adjustment case | Provider blog | [page](https://pinance.vn/case-mtt-dieu-chinh-trung-vinvoice-tendoo/) |
| Food and beer question | Ministry of Finance Q&A | [page](https://portal.mof.gov.vn/hoidapcstc/home/cthoidap/166877) |

## 13. Not verified, or sources disagree

1. Circular 91, Decision 1233, Law 108, Decrees 68 and 141, and the penalties text were read in full-text copies, not compared with the gazette.
2. Decree 174/2025 and dispatch 20931 were read only in summaries. The end date itself is confirmed by the consolidated VAT law.
3. Whether any text after July 2026 amends Decree 254 or Circular 91. Searches showed none.
4. A shop's ordinary loss of connection: no rule found.
5. A summary invoice for cafés: no permission found, and no explicit ban either.
6. Refunds of food **service**, as opposed to returned goods.
7. Voiding an invoice that has been issued but not yet sent: the texts do not address it.
8. Excise on drinks mixed at the counter: only private opinions, all saying no.
9. Storage period in years.
10. How the tax system treats a repeated message, number or code.
11. How Circular 78/2021 ended, and whether Circular 69/2025 was amended.

## 14. Questions for the accountant, most important first

1. For a customer who returns goods, do you confirm an **adjustment** invoice with negative amounts, and a **replacement** only for mistakes? What about refunding a drink or meal that was served?
2. A cashier voids a sale after the invoice was issued but before the end-of-day transmission. Which document do you want?
3. Must every small sale have its own invoice, with no daily summary for buyers who do not ask? Does Art 9(4)(r) ever apply to a café company?
4. The shop loses its internet connection past midnight. Is sending the next day late, or does Art 14(5) apply? What proof should be kept?
5. On 1 January 2027, which date decides the rate: the sale or the payment? Which rate applies to an adjustment in 2027 of an invoice from 2026?
6. For a household business selling packaged goods and prepared drinks: do you need 1% and 3% revenue separated, and the industry group on each line?
7. How do we show a set meal with beer, where the parts have different rates?
8. Is a table-service sale invoiced when the food is served or when the bill is paid?
9. With several shops under one tax code, may all use one symbol and number sequence, or do you prefer one symbol per shop or register?
10. Is it acceptable to enter "Bán cho người tiêu dùng" for every buyer who does not ask?
11. A buyer asks for a company invoice after the sale was issued to a consumer. Is that a replacement, and until when?
12. How many years must invoices and buyer data be kept, for a company and for a household?
13. Are drinks mixed on site outside the excise on sugary drinks from 1 January 2027?
14. How should tips, service charges and delivery fees appear?
