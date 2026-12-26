# Point of sale for a café or a small food shop

<p><b>English</b> · <a href="pos.vi.md">Tiếng Việt</a></p>

Astra has a till that runs in a browser, on a phone, a tablet or a computer. It sells drinks with sizes and toppings, takes cash and VietQR, goes on selling without a connection, and counts the cash at the end of a shift. Every sale takes its ingredients from stock, and every closed shift is posted to the ledger.

This page is for a shop owner, and for whoever installs the till. It describes what runs from this repository today. Astra is pre-release, so read the [limits](#limits) before you use it with real money.

> **Ask your accountant.** The accounts, the tax rates and the tax method on this page are proposals. They are not tax advice. The shop's accountant has to confirm every one of them before the first real sale.

- [Try it with the demo shop](#try-it-with-the-demo-shop)
- [Set up your own shop](#set-up-your-own-shop)
- [A day at the till](#a-day-at-the-till)
- [Without a connection](#without-a-connection)
- [Returns](#returns)
- [Counting the cash and closing](#counting-the-cash-and-closing)
- [Promotions: an agent proposes, a person approves](#promotions-an-agent-proposes-a-person-approves)
- [Retail invoices](#retail-invoices)
- [Limits](#limits)

## Try it with the demo shop

```bash
make k3d-up                               # the whole platform on local Kubernetes
make demo-seed                            # the demo data, once
open http://localhost:8080/pos/           # the till
open http://localhost:8080/desk/          # Desk, where the shop is set up
```

`make demo-seed` fills the tenant `demo-cafe` with a café: two stores with one register each, 30 things to sell with sizes, options and recipes, opening stock, and sales of the last 14 days. Everybody's password is `Astra@123`.

| User | Role | Does |
| --- | --- | --- |
| `vy` | store manager | Sign in at the till first and choose the register for this device |
| `bao`, `tam` | cashiers of the stores CAFE1 (register K1) and CAFE2 (K2) | Then open a shift and sell |
| `nga` | accountant | Accounts, taxes, the bank account, electronic invoices |
| `quan` | admin | Everything above |
| `cafebot` | `release-bot` | The account of an AI agent: it proposes and cannot approve |

The bank account of the demo is fake. Do not send money to it. The tenant `saigon-express` has a smaller café with three things to sell and no sales yet: store manager `phuc`, cashier `yen`.

### Watch a day at the till

```bash
make demo-pos                             # HEADED=1 shows the browser, PAUSE=0 does not wait for Enter
```

The script uses the real till in a browser and checks every figure on the server:

1. `vy` gives the browser register K1, and `bao` opens a shift.
2. Two sales, one in cash and one by VietQR.
3. The connection is cut, and two more sales are made. When it is back, the server has each of them once.
4. A company buys three bottles and wants an invoice. `bao` enters its name and tax code.
5. The company brings a bottle back. `bao` tries to take it and is refused; `vy` takes it back.
6. The cash is counted and the shift is closed.
7. A promotion is proposed with the account of `cafebot`, after a backtest on the seeded sales. The server refuses the approval with that account.
8. It is approved with the account of `vy`, and the till charges less.
9. The promotion is stopped, and the till charges the full price again.

**The script does all of this, with the accounts of these people. No AI model runs, and no person decides anything:** the proposal is a fixed call of the tool, and Enter only continues. To let a real agent propose, see [Promotions](#promotions-an-agent-proposes-a-person-approves).

It needs Node 22.7 or newer and `playwright-core` with a Chromium; the script says how to get them. It takes register K1 from any device that has it, so do not run it while somebody sells there or while that device still has receipts to send. If register K1 still has an open shift, it stops and says which. You can run it again as often as you like.

On **Docker Compose**, run `make infra-up && make dev` in one terminal, and `make demo-seed` and `make demo-pos` in another. The demo was run on Compose with the packaged server, not with `make dev`, and on a new k3d cluster.

### The invoices of the demo

**On the k3d cluster**, the sale to the company and the return each get a test invoice. `make demo-seed` releases the plugin for this, saved and approved with the account of `quan`. The service behind it is a stand-in in the cluster (`partner-sandbox`), **not SePay**, and all these invoices are tests that count for nothing.

**On Docker Compose** there is no stand-in. `make demo-seed` and `make demo-pos` say so, leave the invoices out and do everything else.

To try [SePay's own sandbox](retail-invoices.md#try-it-once-against-sepays-own-sandbox), use another tenant than `demo-cafe`. `make demo-pos` does not start when the invoice plugin of `demo-cafe` may reach anything but the stand-in, because it would send invented sales there.

If your cluster is older than these invoices, run `make k3d-up` once more, then `make demo-reset` and `make demo-seed`: the seed adds nothing to a tenant that has data. Nobody has tried this on an older cluster yet.

### What is not real in the demo data

The sales of the last 14 days are made up. The server dates their shifts, receipts, stock and ledger entries with **the day of the seed**; only the time of each sale lies in the past. Therefore:

- Whatever counts by business day, such as the ledger or a backtest, finds all of these sales on the day of the seed. On that day, a backtest over "1 day" sees the whole two weeks. Later, the days have to reach back to the day of the seed.
- An offer for certain hours or weekdays goes by the time of each sale, so it is calculated as in real life.
- Each of these shifts is marked for review, because its sales are older than the shift. The script reviews them with the account of `vy` and gives that reason.
- On the k3d cluster these sales get test invoices too, dated today. They are made in the background, which can go on after the seed has ended.

`CAFE_DAYS=0 make demo-seed` leaves these sales out. Step 7 of `make demo-pos` needs them. To start over, use `make demo-reset`, which deletes all demo tenants, and then `make demo-seed`.

## Set up your own shop

It takes three people, or one person with three accounts: the **owner** (`admin`), the **accountant** (`accountant`) and the **store manager** (`store-manager`). Follow the order below, because later steps refer to earlier ones.

Everything after step 1 is entered in Desk, at `/desk/`. Its buttons are in English: **New** opens a form, **Create** saves it, **Submit** approves it. Field names follow the language of your browser.

### 1. The shop, its people and their roles

Whoever runs the platform makes the shop and its first administrator. `$TOKEN` is an access token of a platform administrator (`platform` in the demo).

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

The second request adds everybody else too, each with their own role. The owner can send it with their own token. There is no screen for it yet. A new person has to choose a password when they first sign in.

| Role | Who | What they do |
| --- | --- | --- |
| `admin` | Owner | Everything, including the company and its settings |
| `accountant` | Accountant | Accounts, tax rates, the bank account; reads all sales |
| `store-manager` | Store manager | Menu, stock, registers, promotions, returns, closing any shift |
| `cashier` | Cashier | Sells in their own shift; reads only their own sales, and no costs |
| `release-bot` | An AI agent | Proposes promotions and explains shifts; approves nothing |

Give every cashier an account of their own. The cash of a shift is counted against the person who opened it. One person has one role in a shop.

### 2. The company (owner)

1. **Tenant Settings**: language `vi`, time zone `Asia/Ho_Chi_Minh`, currency `VND`. Do this first. Without it the shop's day follows UTC, so in Vietnam it would begin at 7 in the morning. The currency cannot change after the first entry in the ledger.
2. **Company**: legal name, tax code, address and tax method. `Deduction` puts VAT on receipts and into the ledger. `Direct` leaves it out. Ask the accountant which one applies.

### 3. The accounts (accountant)

Create the accounts first, then the two documents that say what they are for, in this order. The till cannot open a shift without both.

| Document | Field | Account the demo proposes |
| --- | --- | --- |
| **Inventory Accounts** | Inventory | 152 |
| | Cost of goods sold | 632 |
| | Goods received: paid from or owed to | 1111 |
| | Goods issued | 642 |
| | Missing and found in a stock count | 1381 and 3381 |
| **Pos Accounts** | Cash, bank | 1111, 112 |
| | Revenue, VAT payable | 511, 33311 |
| | Cash missing and cash found at closing | 1381 and 3381 |
| | Largest difference a cashier may close with | 20,000 VND |

These are the numbers that `make demo-seed` enters. They are a proposal that your accountant has to confirm.

You can also add **Stock Reasons**, such as "Owed to supplier" with account 331. Whoever receives goods then picks a reason and never an account.

### 4. The bank account for VietQR (accountant or owner)

**Pos Bank Account**: the six digits of the bank (BIN), the account number and the holder. Leave the store empty to use it for every store. Check all three twice, because customers will pay into this account. The server records who changed it and when, and a store manager cannot change it.

### 5. Taxes (store manager or owner; the accountant can correct them)

A **Tax Category** has a rate, and can have later rates with the day on which each begins.

> **Before 1 January 2027.** As we read the rules on 25 December 2026, the reduced VAT rate of 8% ends on 31 December 2026, and 10% applies from the next day unless a new text appears. Enter it now: rate `8`, and under *Later rates* the first day `2027-01-01` with rate `10`. Then connect every till once, so that it fetches the new price book. From then on a till changes the rate at midnight by itself, also without a connection. A till that never fetched it goes on with 8%. Your accountant has to confirm which goods have which rate.

Prices include VAT and stay the same when the rate changes. If you want to charge more, change the prices yourself.

### 6. The store and its warehouse (store manager)

1. **Store**: a code, a name and the address on the receipt.
2. **Warehouse**: where the ingredients are, for example the bar. Name the store it belongs to.

### 7. Units, items and options (store manager)

1. **UoM** (units): litre, millilitre, kilogram, gram, cup, bottle. Tick *Allows fractions* for what can be divided.
2. **Item Group**: coffee, other drinks, ingredients. Groups are the tabs on the till.
3. **Item**:
   - An ingredient, such as milk: *Kept in stock*, stock unit litre, and under *Other units* 1 millilitre = 0.001.
   - A drink made to order, such as a latte: *On sale*, with a price and a tax category, and **not** *Kept in stock*.
   - Something sold as it is, such as a bottle of water: both *Kept in stock* and *On sale*.
4. **Modifier Group**: sizes, sugar, toppings. Each option can change the price. *Size code* chooses the recipe of that size, and *Effects on ingredients* says, for example, that "less milk" takes half.

Codes stay for good, because past receipts refer to them. To stop selling something, clear *Active*.

### 8. Recipes and opening stock (store manager)

1. **Recipe**: what one drink is made of, for example 18 g of coffee and 200 ml of milk. Make another one for a size that takes more. Press **Submit**, because a draft is not used.
2. **Stock Entry** with purpose *Receipt*: what you have now, with its cost per unit. Press **Submit**. Under the deduction method, enter costs without VAT.

A drink without a recipe can still be sold. Nothing then leaves the stock. When the shift is closed, it says how many receipts that concerns (*Receipts with items that have no recipe*). That alone does not mark the shift for review, so a shop without any recipe is not told the same thing every day. A drink that has recipes only for other sizes does mark it, because then a recipe is missing.

A recipe that was forgotten or cancelled shows only in this number. If your shop has recipes for all its drinks, look into it whenever the number is not 0: open **Pos Sale Cost** in Desk, enter the shift, choose *NoRecipe* under *Stock check*, press **Filter**, and open a receipt. *Not moved in stock* lists the items by their code. Then submit a recipe for each; it counts from the next sale on.

### 9. The register (store manager)

**Pos Register**: a prefix for receipt numbers (`K1` gives `K1-261231-0042`), the store, the warehouse, and whether it takes cash, VietQR or both. One register belongs to one device.

Then open `/pos/` on that device, sign in as the store manager and choose the register. Sign out. The device is ready for the first cashier.

### For whoever installs it

- **HTTPS.** Browsers give a page what this till needs only over `https://` or on `localhost`. At a plain `http://` network address nobody can sign in; the till says so as soon as it is opened.
- **Address.** The Keycloak client `astra-pos` comes with addresses at `localhost` in two lists, *Valid redirect URIs* and *Valid post logout redirect URIs*. In both, replace them with the address of your installation, ending in `/pos/`. With the first list only, people can sign in but not sign out. Do the same for `astra-desk` with the address ending in `/desk/`.
- **An existing Keycloak** lacks the client `astra-pos`. `KC_ADMIN_PASSWORD=… scripts/keycloak-sync-realm.sh https://your-keycloak` adds it, with the password of the Keycloak user `admin`. The script expects Keycloak under `/auth` at that address. It adds no users and no tenants, and keeps the addresses you have set. Then set your address at `astra-pos` as above; the script names the clients that still have addresses at `localhost`. Do not use `--demo` on a realm that real people use: it adds demo users whose password is public. Before this version the script always added them: [find and remove them](internationalisation.md#demo-users-left-by-the-realm-script) if you ran it.
- **The realm in this repository is for demos.** Its passwords are public, and its client `astra-dev-cli` exchanges a password for a token. Do not use it for a real shop.
- **Home screen.** Add the till to the home screen of the device, so that the browser is less likely to clear its data. *Sending status* on the till says whether the browser has promised to keep it.
- **Upgrading an older Astra CMS.** Read [Upgrading a running system](internationalisation.md#upgrading-a-running-system) first, and back up the database. A shop from before has no **Tenant Settings** yet; create them as in [step 2](#2-the-company-owner).

## A day at the till

1. **Sign in** with your own account, and say that the name on the screen is yours.
2. **Open the shift**: count the cash in the drawer and enter it. This needs a connection.
3. **Sell**: tap an item, choose its options, then *Add to order*, or *Add and pay* for one drink.
4. **Take the money**:
   - *Cash*: tap the amount that the customer hands over. The till shows the change.
   - *VietQR*: show the code. **Look at the shop's banking app** and tap *I have seen the transfer* only when it has arrived. The till does not know, and no bank tells it.
   - *Split the payment*: part in cash, part by transfer.
5. **Print** the receipt, or the ticket for the bar, through the browser. The receipt says that it is not a tax invoice.

If the customer wants an invoice in their name, tap *Customer wants an invoice* before you take the money, and enter the details: [Retail invoices](#retail-invoices).

Only the person who opened the shift can sell in it. A new price or promotion reaches a connected till within 15 minutes, when a shift is opened, or when the connection comes back.

## Without a connection

After it was opened once with a connection, the till opens and sells without one. The receipt is stored on the device before the customer gets it. When the connection is back, the till sends every receipt, and each one counts once even if it was sent several times.

| Works without a connection | Needs a connection |
| --- | --- |
| Selling, with prices and promotions | Signing in |
| Cash, and showing the VietQR code | Opening and closing a shift |
| Printing | Returns |

The header shows how many receipts are waiting. Remember three things:

- **Unsent receipts exist only on that device.** They are lost if the device is lost or broken, or if somebody clears the browser's data.
- **They are sent only while the page is open and the cashier who made them is signed in.** Keep the page open until nothing is waiting. If the cashier does not come back, a store manager can send them.
- **You need another connection to see a VietQR payment**, such as a phone with mobile data. Without one, take cash.

If the server refuses a receipt, the till keeps it, shows it as needing attention, and goes on sending the others.

## Returns

Only a store manager or an admin can take goods back. It needs a connection and an open shift.

1. Sign in as the manager, open *Receipts* and find the receipt by its number.
2. Tap *Return items*, and choose what comes back and how the money is returned.
3. **Wait until the till says *Return saved*, then hand out the money.** If the connection breaks in between, the till says not to pay.

Packed goods go back into stock, drinks that were made do not. The manager can change that for each line. However many returns a receipt has, the customer never gets back more than they paid. A return cannot be cancelled.

## Counting the cash and closing

1. Send all receipts. Then open *Count cash and close shift*. The till stops selling.
2. Count all the cash in the drawer, with the opening cash, and enter the sum.
3. Tap *Close shift*. Only now does the till say what should have been there.

**When it does not match:**

- A small difference, up to the limit in *Pos Accounts*, is accepted and booked as cash missing or cash found.
- Above the limit the till only says that the cash does not match, and not by how much. The cashier may correct the count **once**.
- After that a store manager signs in, counts, and closes. A manager can close with any difference.
- If anything was sold or taken back after the count, the cash has to be counted again.

A closed shift is final. A receipt that arrives later is accepted, gets `-L` behind its number and is posted on its own, and the shift is marked *To be reviewed*. A manager, an accountant or an admin looks into it and submits a **Pos Shift Review** with what they found.

Two receipts can have the same number on paper because of this. Compare the time and the total.

The shift is marked as well when receipts were never submitted, when goods should have been taken from stock and were not, and in these two cases. The shift and its review say how many receipts there are of each:

- *Receipts whose price was not confirmed.* The price differs from the price book, the server could not check it, or the till sold by a menu that had changed before the shift was opened. In the list of sales, *Price check* tells which.
- *Receipts whose time does not fit.* The clock of the device was wrong by more than 10 minutes, or the receipt says it was made more than 10 minutes before the shift was opened.

Nobody has to have done anything wrong: a till that was without a connection for long, or whose clock is not set, does this too. A day without a connection does not mark the shift, even when the menu changes during it. A menu that goes to and fro can: when it is changed back by hand to what it was before, such as evening prices that end or an item that is sold out and switched off again, a receipt made by the other menu that arrives after that is marked, although its price was right. For prices that change with the hour, use a promotion with hours: it does not change the menu. Compare the receipts with the menu of that day and ask the cashier.

## Promotions: an agent proposes, a person approves

A store manager can enter a **Pos Promotion** in Desk and submit it: a percentage or an amount off, buy N and get M free, or a combo price, for chosen items, stores, days and hours.

An AI agent can prepare one. It gets **its own account** with the role `release-bot`. Never give it the token of a manager or the owner, because with that token it could approve.

```bash
scripts/mcp-claude.sh cafebot demo-cafe       # connect Claude Code as the agent of the demo shop
```

The connection lasts about an hour; run the command again to renew it. In your own shop, first sign in to Desk once with the agent's account and choose its password. The script takes that password from `DEMO_PASSWORD`, and it needs the client `astra-dev-cli`, so it is a tool for trying this out.

1. Ask it, for example: "Would 10% off lattes from 2 to 5 pm have paid off last month? Propose it."
2. The agent prices past receipts again with the offer (`pos_promotion_backtest`) and saves a draft (`pos_promotion_propose`). The draft is marked as made by an agent.
3. **A person decides.** Look at the draft in Desk. To see the margin, and whether the offer sells below cost, connect with your own account and run `pos_promotion_backtest` on the draft.
4. Press **Submit** to approve. Only then do tills apply it. **Cancel** stops it early.

The backtest assumes that customers would have bought exactly the same. **It is no forecast.** It covers at most 90 days and 10,000 receipts.

When an account with the role `release-bot` tries to approve, the server refuses, and no tool can approve for anybody. The agent can also list the facts of a shift (`pos_shift_explain`). It does not say why cash is missing.

The server also refuses such an account, whatever other roles it was given, when it tries to change the bank account for VietQR, set a price, change the options of the menu, cancel a promotion, or open, count or close a shift. The role `admin` has no effect on it, so it cannot make itself a second account either. These refusals hold only for an agent with an account of its own: with the token of a person it can do what that person can.

## Retail invoices

The receipt of the till is not a tax invoice. Electronic invoices are made separately, in the background, by a plugin for the provider **SePay**.

> **No invoice has ever been sent to the real SePay.** The plugin was written from SePay's public documentation and has only talked to an imitation of it. Nobody has confirmed that it satisfies the law. Until you have [tried it against SePay's own sandbox](retail-invoices.md#try-it-once-against-sepays-own-sandbox) and your accountant agrees, issue your invoices the way you do today.

### What the shop needs first

1. **Your accountant's answer** on which kind of invoice the shop is registered for. The plugin makes ordinary electronic invoices, not those generated from a cash register: [which kind of invoice](retail-invoices.md#which-kind-of-invoice).
2. **A contract with SePay** for electronic invoices, and the client ID and secret that SePay gives you.
3. **Whoever installed Astra CMS**, to [enter these credentials](retail-invoices.md#enter-the-credentials-of-a-shop). You cannot do it yourself yet. Do not enter them in Desk.
4. **An admin**, to approve the plugin.

Without all this you can sell as usual. The invoices then wait, and none is issued.

### What the cashier does

Nothing for most customers: every sale and every return gets its entry for an invoice by itself. For a customer who wants their name or company on it, **before taking the money**:

1. Tap *Customer wants an invoice*.
2. Enter the *Tax code* and the *Company or buyer name*, and the address and email if the customer gives them. With a company's tax code the till insists on the name, because no invoice can be made without it.
3. Tap *Save*, then take the money.

The buyer cannot be added at the till after the sale. A store manager, an accountant or an admin can still correct it in Desk, under **Pos Invoice**, as long as no invoice can exist.

Once a real invoice is issued, its number and lookup code show on the receipt, on the screen and on paper, when you open it again under *Receipts* with a connection. For an invoice from a trial with the sandbox, the screen says *Test invoice without legal value*, and the paper says nothing about it. With any other status, neither mentions an invoice.

### What the accountant does

Look at **Pos Invoice** in Desk every day before closing time. Nobody is alerted when an invoice is stuck, and SePay takes invoices with today's date only. *Status* tells how far each one is:

| Status | What to do |
| --- | --- |
| *Issued* | Nothing, unless *For the accountant to check* is set: the amounts or the buyer differ from the receipt, or SePay does not say them. Then compare it with the receipt in SePay's portal |
| *Pending*, *Issuing* | Usually wait. If it stays so, *Reason* says what it waits for. While a request is under way, nobody can send again or enter an invoice; after a day at most it becomes *Unclear* |
| *Refused* | There is no invoice. Correct what *Reason* says and save; it is sent again |
| *Unclear* | **There may be an invoice already.** See below |
| *Issued (test)* | It was made in the sandbox and does not count |

**Unclear** means that a request went out and nobody can tell whether it made an invoice. Nothing is sent again by itself, because the customer could get two. Look in SePay's portal, or ask SePay, with the name of the document as the reference. Then an accountant or an admin does one of two things:

- **The invoice exists:** enter its series, its number and why in the three fields for an invoice *made elsewhere*, and save.
- **It certainly does not exist:** write how you know into *Send again because*, and save. Finding nothing once is not enough, because SePay may still be working on it. If you are not sure, do not send.

Check the receipt before you save: an invoice that was entered for the wrong receipt [cannot be taken back](retail-invoices.md#an-invoice-made-in-the-providers-portal).

Read [When an invoice may exist](retail-invoices.md#when-an-invoice-may-exist) before the first time. For invoices that missed their day, see [Another date](retail-invoices.md#another-date), and for everything that does not work yet, [What is missing](retail-invoices.md#what-is-missing).

## Limits

**Sales and money**

- Sales that were not sent are lost with the device, or when the browser's data is cleared.
- Sales are sent only while the page is open and somebody is signed in: the cashier who made them, or a manager who sends them for that cashier.
- No bank confirms a VietQR payment. The cashier says that they have seen it.
- Money given back for an order that was never finished leaves no record, on the device or on the server. If the cash of two shifts differs because of it, the people have to explain it.
- A shift with more than 20,000 receipts cannot be closed.
- A cash sale of a drink with two options takes 7 taps through the order, or 6 with *Add and pay*. *New order* is one more.

**Before the new year**

- The VAT rate of 10% has to be entered before 1 January 2027, and every till has to have fetched the new prices by then.

**Never tried**

- Electronic invoices with the real SePay.
- Safari and iOS, or any real phone or tablet. The till was tried in Chrome on a computer, at the sizes of phones and tablets.
- A real receipt printer.
- A screen reader.
- Scanning the VietQR code with a bank app. The code follows the published format, but no bank has read it. Try it with a small amount first.

**Not there yet**

- Purchase orders and what you owe to suppliers, tables and split bills between guests, loyalty points, delivery platforms, cash drawers and scales.
- Managers limited to one store: a store manager sees every store of the shop.
- A screen for adding people.

The full list, with the code and the tests behind it, is in [What runs today](what-runs-today.md). How to run the tests of the till is in [CONTRIBUTING.md](../CONTRIBUTING.md#tests).
