# Electronic invoices of receipts

[Tiếng Việt](retail-invoices.vi.md)

Every submitted receipt of a shop gets one `PosInvoice`, and a country plugin has it issued in the background. This page is for the people who run that: the operator of the server, the owner of a shop and the accountant. What runs is listed in [what runs today](what-runs-today.md); how plugins work is in the [plugin tiers guide](plugin-tiers.md).

**Nobody has confirmed that this satisfies the law of any country.** The plugin for SePay eInvoice in Vietnam is written from SePay's public documentation, as read on 25 December 2026. It has only ever talked to an imitation of SePay.

## Enter the credentials of a shop

An operator of the server does this. A shop cannot do it for itself yet.

The server reads the values from files in one directory, `/etc/astra/partners` unless `ASTRA_PARTNERS_DIRECTORY` names another. Each value is one file, and its name says whom it is for: `<tenant>.<plugin ID>.<name>`. The plugin of SePay, `retail-einvoice-sepay`, reads these names:

| Name | Needed | Meaning |
| --- | --- | --- |
| `sandbox-client-id`, `sandbox-client-secret` | yes | The shop's access to SePay's sandbox. Approving the plugin always tries it out there |
| `production-client-id`, `production-client-secret` | for real invoices | The shop's access to the real service |
| `environment` | no | `sandbox` unless it says `production`. Only the second one makes real invoices |
| `sandbox-account`, `production-account` | with several accounts | The ID of the invoice account at SePay to use |
| `sandbox-series`, `production-series` | with several symbols | The symbol to use, for example `C26TSE`. It changes every year, so it has to be changed every year |

On Kubernetes the directory is the Secret `astra-partners`, which `deploy/k8s/base/astra-server.yaml` mounts when it exists. Put each value into a file of its own outside the repository, so that it is not left in the history of your shell, and create the Secret from them. `my-shop` stands for the tenant:

```bash
umask 077 && mkdir -p ~/astra-partners && cd ~/astra-partners
# With an editor, write the client ID and the secret that SePay gave the shop into these two files:
#   my-shop.retail-einvoice-sepay.sandbox-client-id
#   my-shop.retail-einvoice-sepay.sandbox-client-secret
kubectl -n astra create secret generic astra-partners --from-file=. --dry-run=client -o yaml \
  | kubectl -n astra apply --server-side --force-conflicts -f -
```

The same command replaces the Secret later. Keep the files of all shops together, because what is missing in the directory is removed from the Secret. The server needs no restart: Kubernetes brings a change into the running pods, usually within about a minute, and every call reads the files again.

A plugin is given only its own values, and only those of the tenant it is called for. The server keeps them out of logs, error texts, the API and the answers to AI agents. They are not in the database. Whoever may read Secrets in the namespace, or run commands in the pod, can read them, so restrict both, and have the cluster encrypt its Secrets at rest.

## Try it once against SePay's own sandbox

Nobody has done this yet. Do it before the first real invoice.

1. Get a client ID and a client secret for SePay's sandbox from SePay, and enter them as above. Leave `environment` out.
2. Build the plugins with `scripts/build-plugins.sh`. Take `retail-einvoice-sepay-1.0.0.jar`, not the file that ends in `-sandbox.jar`: that one is for the imitation.
3. Create the `Company` of the tenant with its tax code and tax method, and propose the jar as an `AppRelease` for the slot `einvoice.retail`. An admin approves it. The server now asks the sandbox for three trial receipts and repeats two of them. If the approval is refused, the answer says why.
4. Sell something at the till, and give one piece of it back.
5. Open both `PosInvoice` documents after a few minutes. Both should be `Issued`, without a mark for the accountant to check.
6. Compare them with SePay's portal: number, symbol, date, buyer, each line, the VAT and the total, and that the return is an adjustment below zero that names the first invoice.
7. Sell once more with a buyer who has a tax code, and once with a discount. Compare again, and show the results to the accountant.
8. Look for differences from the documentation in `reason`. The plugin has to be corrected when SePay answers otherwise than its pages say.

Only then enter the `production-…` values, and `production` as `environment`.

## Receipts that have no invoice yet

A store manager, an accountant and an admin can list them. `open` is true for all of them, and `reason_code` says what holds them up:

```
GET /api/doc/PosInvoice?open=true
GET /api/doc/PosInvoice?open=true&reason_code=retail-einvoice-sepay.another-day
```

| `reason_code` | What to do |
| --- | --- |
| `retail-einvoice-sepay.setting-missing`, `.login-refused` | The operator enters the credentials. The invoices go out by themselves |
| `retail-einvoice-sepay.quota`, `.account-blocked` | Top up, or settle it with SePay. The invoices go out by themselves within about ten minutes |
| `retail-einvoice-sepay.another-day` | SePay takes invoices with today's date only. The accountant decides which date is right. If it is today, enter it as `invoice_date` and save |
| `retail-einvoice-sepay.refused` | Read `reason`, correct the buyer or the goods, and save |
| `retail-einvoice-sepay.unconfirmed`, `.not-issued` | SePay does not know whether an invoice was made. See below |
| `pos.invoice.other-provider` | Another provider may have made the invoice. See below |

**When an invoice may exist, nothing is sent a second time by itself.** Ask the provider about the receipt ID, which is the name of the document. If the provider confirms that it has no invoice, an accountant or an admin writes that into `resend_reason` and saves. The sentence is kept in `releases` with the name and the time, and the invoice is sent again. If an invoice does exist, do not do this: the receipt would get two. A store manager and an AI agent cannot do it.

`to_check` is true for an invoice that was issued but does not agree with its receipt. The plugin checks the amounts before it sends and refuses what would not agree, so this should be rare. List them with `GET /api/doc/PosInvoice?to_check=true`.

## Which kind of invoice

In Vietnam there are invoices generated from a cash register, and ordinary electronic invoices with a code of the tax authority. SePay's public pages describe only ordinary invoices with a code, and say nothing about the other kind.

- **For ordinary invoices:** Decree 254/2026, as we read it on 25 December 2026, does not oblige a seller who is registered for ordinary electronic invoices to register for those from a cash register as well. We found no group of cafés or small food shops that is barred from them.
- **Against:** a seller who is registered only for invoices from a cash register has to change the registration first. Ordinary invoices need a digital signature on each one. They get their code from the tax authority, so there is no finished invoice while the connection is down.

This is our reading and not advice. Ask the accountant which kind the shop is registered for before you use the plugin.

## What is missing

- A shop cannot enter its own credentials.
- An issued invoice with a mistake in it cannot be replaced from here. Do that in the provider's portal.
- When many receipts need another date, each one is saved by itself.
- Nobody is alerted when invoices wait or have to be checked. Somebody has to look at the lists.
- What the tax authority does with an invoice after accepting it is not followed up.
- That a line without a VAT rate is sent as not taxable is an assumption. An accountant has to confirm it.
- Receipts from before this existed have no invoice, and neither can their returns be invoiced.
