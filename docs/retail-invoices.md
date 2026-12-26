# Electronic invoices of receipts

[Tiếng Việt](retail-invoices.vi.md)

Every submitted receipt of a shop gets one `PosInvoice`, and a country plugin has it issued in the background. This page is for the people who run that: the operator of the server, the owner of a shop and the accountant. What runs is listed in [what runs today](what-runs-today.md); how plugins work is in the [plugin tiers guide](plugin-tiers.md).

**Nobody has confirmed that this satisfies the law of any country.** The plugin for SePay eInvoice in Vietnam is written from SePay's public documentation, as read on 25 December 2026. It has only ever talked to an imitation of SePay.

## Enter the credentials of a shop

An operator of the server does this. A shop cannot do it for itself yet.

The server reads the values from files in one directory, `/etc/astra/partners` unless `ASTRA_PARTNERS_DIRECTORY` names another. Each value is one file, and its name says whom it is for: `<tenant>.<plugin ID>.<name>`. The plugin of SePay, `retail-einvoice-sepay`, reads these names:

| Name | Needed | Meaning |
| --- | --- | --- |
| `environment` | yes | `production` for real invoices, `sandbox` for trying it out. There is no default: until one is entered, nothing is issued for any sale |
| `sandbox-client-id`, `sandbox-client-secret` | yes | The shop's access to SePay's sandbox. Approving the plugin always tries it out there, whatever `environment` says |
| `production-client-id`, `production-client-secret` | for real invoices | The shop's access to the real service |
| `sandbox-account`, `production-account` | with several accounts | The ID of the invoice account at SePay to use |
| `sandbox-series`, `production-series` | with several symbols | The symbol to use, for example `C26TSE`. It changes every year, so it has to be changed every year |

On Kubernetes the directory is the Secret `astra-partners`, which `deploy/k8s/base/astra-server.yaml` mounts when it exists. Put each value into a file of its own outside the repository, so that it is not left in the history of your shell, and create the Secret from them. `my-shop` stands for the tenant:

```bash
umask 077 && mkdir -p ~/astra-partners && cd ~/astra-partners
# With an editor, write the client ID and the secret that SePay gave the shop into the first two files,
# and the word sandbox into the third:
#   my-shop.retail-einvoice-sepay.sandbox-client-id
#   my-shop.retail-einvoice-sepay.sandbox-client-secret
#   my-shop.retail-einvoice-sepay.environment
kubectl -n astra create secret generic astra-partners --from-file=. --dry-run=client -o yaml \
  | kubectl -n astra apply --server-side --force-conflicts -f -
```

The same command replaces the Secret later. Keep the files of all shops together, because what is missing in the directory is removed from the Secret. Only the test access of the demo tenant `demo-cafe`, which `make k3d-up` enters on a local cluster, stays. The server needs no restart: Kubernetes brings a change into the running pods, usually within about a minute, and every call reads the files again.

The platform hands a plugin only its own values, and only those of the tenant it is called for. The server keeps them out of logs, error texts, the API and the answers to AI agents. They are not in the database. Whoever may read Secrets in the namespace, or run commands in the pod, can read them, so restrict both, and have the cluster encrypt its Secrets at rest.

**An approved plugin could read the values of every shop.** A Tier 1 plugin runs inside the server. Nothing stops its code from opening the files that the server can open, and those of all tenants on that server are among them. The only guard is the admin who approves the jar, and an admin of one tenant approves for a server that others use too. Approve only a jar that you built from source you have read, or that comes from somebody you would give all these values to. Where the admins of the tenants do not trust each other, run a server for each.

### When you change the account or the environment

An invoice that is under way belongs to the client ID and the environment it was sent to. After a change it becomes `Unclear`, because the new account would not know it. Enter the former values again and it goes on by itself, or look there first and decide as described [below](#when-an-invoice-may-exist). Decide only 130 minutes after the change, because SePay may still be working on the last request; here the server does not hold you back. To avoid this, wait until no invoice in `GET /api/doc/PosInvoice?open=true` has `attempts` above zero. A new secret for the same client ID changes nothing.

## Try it once against SePay's own sandbox

Nobody has done this yet. Do it before the first real invoice.

1. Get a client ID and a client secret for SePay's sandbox from SePay, and enter them as above, with `sandbox` as `environment`.
2. Build the plugins with `scripts/build-plugins.sh`. Take `retail-einvoice-sepay-1.0.0.jar`, not the file that ends in `-sandbox.jar`: that one is for the imitation and cannot make real invoices.
3. Create the `Company` of the tenant with its tax code and tax method, and propose the jar as an `AppRelease` for the slot `einvoice.retail`. An admin approves it. The server now asks the sandbox for three trial receipts and repeats two of them. If the approval is refused, the answer says why.
4. Sell something at the till, and give one piece of it back.
5. Open both `PosInvoice` documents after a few minutes. Both should be `Issued (test)` with `Test` as `environment`, and `to_check` should be false.
6. Compare them with SePay's portal: number, symbol, date, buyer, each line, the VAT and the total, and that the return is an adjustment below zero that names the first invoice.
7. Sell once more with a buyer who has a tax code, once with a discount and once with a combo, and give a part of each back. Compare again, and show the results to the accountant.
8. Look for differences from the documentation in `reason`. The plugin has to be corrected when SePay answers otherwise than its pages say.
9. Find out how long SePay does not find a request that it is working on. Send an invoice through SePay's API with a `reference_code` of your own, and ask for `GET /v1/invoices/{reference_code}` every few seconds until the 404 ends. Then send the same `reference_code` again, once while the 404 lasts and once afterwards, and see whether SePay refuses it with a 409. Whoever [has an invoice sent again](#when-an-invoice-may-exist) needs to know both.
10. Look at the details of the return's invoice in SePay's API: are `total_amount` and `tax_amount` below zero? SePay's pages do not say so. If they are not, every return gets `to_check`, and the plugin has to be corrected. Look at `buyer` as well, for a company, for a branch whose tax code has a dash, for a person and for a buyer without any details: does it say the name and the tax code that were sent? If not, all such invoices get `to_check` with `other-buyer` or `buyer-missing`.

### Questions for SePay

One trial does not show the longest time that something can take. Ask SePay before you use the plugin for real invoices:

- How long can `GET /v1/invoices/{reference_code}` answer 404 although the request has arrived? Can that take longer than two hours?
- Can an invoice exist that `GET /v1/invoices/{reference_code}` never finds, for example after a result that SePay could not confirm? How does the shop learn of it?
- Is a second request with the same `reference_code` always refused with a 409, also while the first one is still being worked on, and after it has failed?
- Which fields does a buyer with a company's tax code need, and how is the code of a branch written: `0312345678-001` or without the dash?
- Are the amounts of a decreasing adjustment below zero in the details of the invoice?
- Which values of `provider_status` mean that the tax authority has rejected an invoice?
- How is a request worded that failed for want of quota, and can it be recognised by a code?

Only then enter the `production-…` values, and `production` as `environment`.

Invoices of the sandbox count for nothing, and the receipts of this trial still have none: they stay in the list of receipts without an invoice. Changing the environment does not send them again. `GET /api/doc/PosInvoice?environment=Test` lists them. For each one that was a real sale, an accountant or an admin opens the `PosInvoice` and saves it, and a real invoice is made. A return waits until its sale has one. The date is a decision as well: see [another date](#another-date).

## Receipts that have no invoice yet

A store manager, an accountant and an admin can list them. `open` is true for all of them, and `reason_code` says what holds them up:

```
GET /api/doc/PosInvoice?open=true
GET /api/doc/PosInvoice?open=true&reason_code=retail-einvoice-sepay.another-day
```

These codes come from the plugin. In the document they start with `retail-einvoice-sepay.`:

| `reason_code` | What to do |
| --- | --- |
| `environment-missing`, `setting-missing`, `login-refused` | The operator enters the environment, or the client ID and secret |
| `quota`, `account-blocked` | Top up, or settle it with SePay. It takes up to ten minutes until SePay is asked again |
| `no-series`, `several-series`, `several-accounts`, `no-account`, `store-unknown` | The operator enters which symbol or account to use, or somebody corrects it at SePay |
| `another-day` | SePay takes invoices with today's date only. The accountant decides which date is right. See [another date](#another-date) |
| `refused` | Read `reason`, correct the buyer or the goods, and save |
| `buyer-name-missing` | The buyer gave the tax code of a company without its name. Enter the name and save |
| `quantity-too-fine`, `rate-unknown`, `not-exact` | SePay cannot express this receipt. [Make the invoice in SePay's portal and enter it](#an-invoice-made-in-the-providers-portal) |
| `not-accepted` | Nothing yet. The invoice exists, and the tax authority has not accepted it so far |
| `never-accepted` | The tax authority has rejected the invoice, or has not accepted it for 130 minutes. Look at it in SePay's portal and [decide](#when-an-invoice-may-exist) |
| `lost` | Nothing yet. The answer of SePay was lost, and the invoice is looked for |
| `unanswered`, `unconfirmed`, `unknown-answer`, `request-unknown`, `taken`, `not-issued` | [An invoice may exist](#when-an-invoice-may-exist) |

These come from the platform:

| `reason_code` | What to do |
| --- | --- |
| `pos.invoice.other-provider`, `pos.invoice.other-account`, `pos.invoice.provider-gone` | [An invoice may exist](#when-an-invoice-may-exist) at another provider, or in another account or environment |
| `pos.invoice.resend-refused` | It was asked for again and refused, and the earlier request [may have made an invoice](#when-an-invoice-may-exist). `reason` says what was wrong this time |
| `pos.invoice.too-long` | A request has been under way for more than a day. [An invoice may exist](#when-an-invoice-may-exist) |
| `pos.invoice.only-test` | The invoice was made in the sandbox. An accountant saves the document to have a real one made |
| `pos.invoice.original-is-test` | The return waits for a real invoice of its sale |
| `pos.invoice.original-recorded` | The invoice of the sale was entered by hand. Correct it in the provider's portal, and enter the correction |

What the operator or SePay has put right goes out by itself, **but only on the day of the sale.** SePay takes invoices with today's date only. What still waits at midnight is refused with `another-day`, and an accountant has to decide. So is a sale whose time cannot be right, because the clock of the device was wrong, when it reached the server on another day than the business date of its shift. When it arrived on that date, the invoice carries the time of its arrival.

`to_check` is true for an invoice that was issued but does not agree with its receipt: other amounts (`differs`), or another name or tax code of the buyer (`other-buyer`). Spaces and letter case do not count. It is also true when SePay does not say the amounts (`amounts-missing`) or the buyer (`buyer-missing`). Compare such an invoice with the receipt in SePay's portal. The plugin checks the amounts before it sends and refuses what would not agree, so this should be rare. Another buyer can appear when an invoice was sent again with a corrected buyer and the first one turned up after all. List them with `GET /api/doc/PosInvoice?to_check=true`.

### Another date

The accountant enters today as `invoice_date` in the `PosInvoice` and saves. For all receipts of a day at once, they create a `PosInvoiceDate` with `business_date`, `invoice_date` and a `note`, for one `store` if needed, and submit it. It takes every receipt of that day that has no invoice and cannot have one, up to 1,000 at a time, and also those that have only one of the sandbox. `changed` says how many were sent, and `left_out` how many still had none. Submit another one when there are more than 1,000. Whether an invoice may carry a later date than its sale is for the accountant to know.

### When an invoice may exist

**Nothing is sent a second time by itself**, neither after saving nor with a new version of the plugin. The document is `Unclear`. The plugin counts as refused only what SePay's documentation says has made no invoice. Everything else, also what SePay reports as failed later on, is left to a person. `GET /api/doc/PosInvoice?status=Unclear` lists them.

This also holds when no answer came at all. The plugin then looks for the invoice for 130 minutes, which is longer than SePay says it works on a request. If SePay still answers with a 404 after that, the document becomes `Unclear`. The 404 does not prove that there is no invoice, because SePay says that it may have made one without being able to confirm it. When SePay says that an invoice exists and does not find it, or the tax authority does not accept it, the document becomes `Unclear` after 130 minutes as well. The plugin goes on looking every ten minutes, and an invoice that turns up is taken over by itself.

While a request is under way, nobody can send again or enter an invoice; the server refuses it until the document is `Issued`, `Refused` or `Unclear`. That lasts a day at most, whatever the provider answers. When the shop has no provider any more, it ends a little over two hours after the last call. As long as an invoice may exist, the buyer and the date stay as they were sent.

After a change of provider, account or environment the document becomes `Unclear` at once. Decide only 130 minutes after the change then, because the former provider may still be working on the last request.

Ask the provider about the receipt ID, which is the name of the document. Then an accountant or an admin does one of these:

- **There is no invoice.** Write how you know into `resend_reason` and save; the buyer and the date can be corrected in the same save. The invoice is sent again. If one does exist, do not do this: the receipt would get two. When the new request is refused, the document is `Unclear` again and not `Refused`, because the first request may still have made an invoice. The plugin does not look by itself any more then. Correct what `reason` says, and enter `resend_reason` once more.
- **There is one.** Enter it as below.

### An invoice made in the provider's portal

An accountant or an admin enters `record_series`, `record_number` and `record_reason` in the `PosInvoice` and saves. The receipt then counts as invoiced, and nothing is ever sent for it again. A slip can be corrected by entering all three again. One number can be entered for one receipt only. If the invoice carries another date than the sale, enter it as `invoice_date` in the same save; it can be any day from the day of the sale to today. A return of such a sale cannot be sent from here either, because the provider does not find the original under our reference. Correct the invoice in the portal and enter that one too.

**An invoice that was entered for the wrong receipt cannot be taken back.** That receipt now counts as invoiced, and nothing is sent for it any more. The accountant does this:

1. Find out in the provider's portal whether the wrong receipt has an invoice of its own. If not, make one there.
2. Enter that invoice in the `PosInvoice` of the wrong receipt, all three fields again. Its former number is then free.
3. Enter the first invoice in the `PosInvoice` of the receipt that it belongs to.

Who decided what, when and why stays in `releases`. A store manager and an AI agent cannot do any of this.

## Which kind of invoice

In Vietnam there are invoices generated from a cash register, and ordinary electronic invoices with a code of the tax authority. SePay's public pages describe only ordinary invoices with a code, and say nothing about the other kind.

- **For ordinary invoices:** Decree 254/2026, as we read it on 25 December 2026, does not oblige a seller who is registered for ordinary electronic invoices to register for those from a cash register as well. We found no group of cafés or small food shops that is barred from them.
- **Against:** a seller who is registered only for invoices from a cash register has to change the registration first. Ordinary invoices need a digital signature on each one. They get their code from the tax authority, so there is no finished invoice while the connection is down.

This is our reading and not advice. Ask the accountant which kind the shop is registered for before you use the plugin.

## What is missing

- A shop cannot enter its own credentials.
- An issued invoice with a mistake in it cannot be replaced from here. Do that in the provider's portal. SePay does not adjust an invoice that was replaced, so a later return of that sale has to be made in the portal as well, and entered.
- Apart from another date, each receipt that needs a person is settled by itself.
- SePay's documentation does not say how a request that failed for want of quota is worded. The plugin asks for the quota before it sends, and recognises such a failure only when the words fit and no quota is left. Any other one becomes `Unclear`.
- When no store is registered at SePay, the invoice does not name the store. As we read the rules for household businesses, one with several stores needs the address there. Ask the accountant.
- Nobody is alerted when invoices wait or have to be checked. Somebody has to look at the lists.
- What the tax authority does with an invoice after accepting it is not followed up.
- That a line without a VAT rate is sent as not taxable is an assumption. An accountant has to confirm it.
- Receipts from before this existed have no invoice, and neither can their returns be invoiced.
