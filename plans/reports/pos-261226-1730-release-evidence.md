# What stands behind each claim about the point of sale

Final runs of 26 December 2026. "Coordinator" means that the result was reported to me and I did not run it.

| What | Result | At | Run by |
| --- | --- | --- | --- |
| Java, full suite | 885 green, none skipped | 6c57fc4 | coordinator |
| JS | 350 green | 6c57fc4 | coordinator |
| DAY | all 14 steps | 6c57fc4 | coordinator |
| CONTEXT | 69 checks, 20 of 20 runs green; before 31f40fa it was green or red by chance | 7b353af | coordinator |
| SEPAY | 32 green; the plugin has not changed since | 6bcad08 | me |
| SCREEN | all passed, 84 checks | 7dda26f | me |
| DEMO | `k3d-up.sh`, `demo-seed.sh` and `make demo-pos` from a clean k3d cluster; all 9 steps, again after `demo-reset.sh`; the PostgreSQL, Redis and Seata images were loaded beforehand | 53b0be5 | another agent |

After 6c57fc4 only documents and scripts changed: `k3d-context-test.sh`, `k3d-up.sh`, `keycloak-sync-realm.sh`, `demo-seed.sh` and `lib/demo-common.sh`. After 53b0be5 `k3d-up.sh` only got longer waits.

How to run each kind of proof (JDK 25; Docker where marked):

- **Java:** `./mvnw -pl astra-server -am test -Dtest=<class> -Dsurefire.failIfNoSpecifiedTests=false` (Docker). A name such as `PosSaleTest.x` is a test method.
- **JS:** `make test-js`. Quoted names are the names of tests.
- **SCREEN:** `scripts/till-screen-test.sh` (Chromium, no server). **DAY:** `scripts/till-browser-test.sh` (Docker, Chromium, real Keycloak).
- **SEPAY:** `./mvnw -pl astra-apps/express-integrations/retail-einvoice-sepay -am test`, against an imitation of SePay.
- **BENCH:** `scripts/bench/pos/run.sh`. **CONTEXT:** `scripts/k3d-context-test.sh` (stand-ins). **DEMO:** `make demo-seed && make demo-pos`.
- **SETUP:** a run of 26 December at cbc6ffd through the forms of Desk; its script is outside the repository (`pos-docs-tools/setup.mjs`), so nobody can repeat it from there.
- **Read:** seen in the code or a DocType; no test.

## docs/what-runs-today (.md, .vi.md)

### Stock ledger, ERP core, recipes, stock documents

| Claim | Proof |
| --- | --- |
| Append-only, moving average, below zero and revaluation, posts once, reversed at original value | `StockLedgerTest`: theLedgerIsAppendOnlyEvenForItsOwner, costsFollowTheMovingAverageThroughAShortageAndBack, aVoucherPostsOnceAndIsReversedOnce, goodsLeftByAReversalKeepAPossibleCost |
| Balances rebuilt; who may read; earlier dates change no earlier cost | `StockLedgerTest`: balancesAreRebuiltFromTheLedgerWhileStockMoves, costsAreForWhoeverMayReadWarehouses, anEarlierDateIsRecordedAndChangesNoCostBeforeIt |
| One company, codes stay, units and factors, permissions, later rates, stock unit fixed | `ErpCoreTest`: aTenantHasOneCompany, aMasterKeepsTheCodeOthersReferTo, otherUnitsConvertToTheStockUnit, anAccountantEntersARateBeforeItsDay and the role tests; `StockLedgerTest`: theStockUnitIsFixedByTheFirstMovement, anItemWithStockStaysStocked |
| A till without a connection changes the rate at midnight | `PosTillApiTest`.aNightWithoutAConnectionAndANewVatRateMarkNothing; `PosPricingTest`.aRateThatStartsLaterIsInTheBookBeforeItsDay; shared cases in JS. No browser was left open over midnight |
| The tax method decides whether there is VAT | `PosShiftCloseTest`.withoutVatOnTheReceiptsThereIsNoneInTheVoucher; `PosSaleTest`.aLineWithoutVatAgreesWithABookThatHasNone |
| Recipes: sizes, waste, batches, one active, shares, gaps do not stop a sale | `RecipeExpanderTest` (all); `RecipeTest`: aNewRecipeReplacesTheActiveOneOfItsSizeAndCancellingRevivesNone, oneSizeInTwoSpellingsHasOneActiveRecipe, anItemChangedAfterwardsNeverStopsASale |
| Who sees recipes | `RecipeTest`: aStoreManagerWritesRecipes, anAccountantReadsRecipesOnly, aCashierDoesNotSeeRecipes, anAgentDoesNotSeeRecipes |
| Stock documents post both ledgers, are taken back, one set of accounts, reasons, dates | `StockDocumentsTest`: theInventoryAccountsEqualTheStockAfterEveryDocument, aReasonNamesAnAccountThatFitsItsPurpose, aWarehouseWithStockKeepsItsInventoryAccount, anAccountWithABalanceDoesNotBecomeAnInventoryAccount, whatPostedOppositeAnAccountThatHoldsStockNowIsNotCancelled, aDraftIsDatedTheDayItIsSubmitted, oneItemIsCountedInSeveralUnits, theSuppliersLineIsPostedToTheDong |
| Limit: input VAT is not booked by itself; a change of accounts waits for postings | Read (no code books input VAT); `StockDocumentsTest`.anAccountAndAPostingCannotChangeTogether |

### Prices

| Claim | Proof |
| --- | --- |
| Options, sizes, promotions of every kind, limits by day and hour, past midnight, priority | shared cases in `pos-pricing-cases.json`, run by `PricingCasesTest` and by JS "shared case: …"; `PosPricingTest`: aModifierGroupIsCheckedBeforeATillSeesIt, aPromotionSaysWhatItsKindNeedsAndNothingElse |
| `release-bot` only drafts; a manager approves own drafts | `PosPricingTest`: anAgentProposesAPromotionAndCannotApproveOne, aManagerApprovesTheirOwnDraftAndStopsItEarly |
| The book: written by the server only, 409 when unchanged, priced again with exactly it, rules number | `PosPricingTest`: nobodyWritesOrChangesABook, aCashierFetchesTheCurrentBook, aSaleIsPricedAgainWithTheBookOfItsTill, aBookForOtherRulesIsNeverPricedWithTheseOnes |
| Below 60 KB for 300 items | `PosPricingTest`.aMenuOfThreeHundredItemsIsASmallDownload; BENCH 29.9 KB with shorter names |
| VAT per line, discount split without loss | shared cases; `PriceBookTest`.aSplitGivesAwayEverythingAndNeverMoreThanALineCosts |
| Not always the best price; an added item can cost more than its price | Read (`MenuPriceBook`, "Not always the best price"); figures taken out, see below |

### Server side of the till

| Claim | Proof |
| --- | --- |
| One open shift per register, bound device, both sets of accounts, next receipt number | `PosSaleTest`: ofShiftsOpenedAtOnceOneOpens, aCashierOpensAShiftOnTheBoundDevice, aNewShiftCountsOnFromTheReceiptsOfTheDay; `PosShiftCloseTest`.aShiftNeedsBothSetsOfAccountsWhenItOpens |
| Only a fingerprint of the device | `PosTillApiTest`.aCashierCannotLearnTheCodeOfAnotherDevice; JS "the server tells a fingerprint of the device, and is sent its name" |
| Sent several times is one sale; refused only when malformed, too long, number taken, shift closed or not theirs | `PosSaleTest`: aSaleSentAgainIsOneSale, aMalformedSaleIsRefused, aSaleHasAtMostTwoHundredLines, aReceiptNumberIsUsedOnce, aCashierSellsOnlyInTheirOwnOpenShift; `PosTillApiTest`: aReceiptHasAtMostFiftyPayments, textsOfADeviceHaveALimitFarAboveWhatATillSends |
| `price_check` with its reasons, `OldBook` | `PosSaleTest`: aSaleIsPricedAgainAndNeverRefusedForItsPrice, aBookWithUnknownPriceRulesIsAReasonOfItsOwnAndTheSaleIsKept; `PosTillApiTest`: pricesFromBeforeTheShiftAreMarkedAndTheShiftWithThem, aMenuThatChangesDuringTheShiftMarksNothing (also a shift that was opened without a menu) |
| `time_differs` after 10 minutes, not for late arrival | `PosSaleTest`.aWrongClockIsFlaggedAndALateSaleIsNot |
| Costs hidden from cashiers; 503 with `Retry-After` | `PosSaleTest`: aCashierReadsTheirOwnSalesAndNoCosts, aSaleThatMeetsAChangingItemIsSentAgain |
| Returns | `PosSaleTest`: returnsGiveBackExactlyWhatWasSoldToTheLastDong, whatWasSoldCanGoBackHoweverManyRowsItTakes, aCashierCannotTakeGoodsBack, aDraftShowsWhatAReturnWillPay, twoReturnsOfOneLineAtOnceDoNotRefundItTwice |
| Counting: limit, amount untold, one correction, new count after a receipt | `PosShiftCloseTest`: aCashierCountsWithoutBeingToldWhatIsMissing, aCashierCorrectsTheCountOnce, aCountHoldsUntilTheNextReceipt, theSameAmountIsCountedAgainAfterACardSale, aManagerClosesWithAnyDifference |
| The voucher | `PosShiftCloseTest`: aShiftPostsWhatItsReceiptsSay, aShiftIsPostedOnItsOwnDayAndALateSaleToday, inventoryAccountsFollowTheStock |
| What marks a shift, and what does not | `PosShiftCloseTest`: goodsThatShouldHaveBeenTakenMarkTheShift, aShopWithoutRecipesIsNotToldToReviewEveryShift; `PosTillApiTest`: pricesFromBeforeTheShiftAreMarkedAndTheShiftWithThem, aReceiptNamesWhoWroteItAndADraftWithMoneyIsCounted |
| Late sales, `-L`, `after_closing`, search by printed number | `PosShiftCloseTest`: aLateSaleIsBookedOnItsOwnAndCanBeReturned, aLateSaleNeverTakesANumberOfTheNextShift, aSaleMadeAfterClosingIsMarkedAndCountedApart, theNumberOnThePaperFindsEveryReceiptThatHasIt |
| A manager sends what a cashier sold; who counted and who sent | `PosTillApiTest`: aManagerSendsWhatACashierSold, whoeverLooksAtAShiftIsToldWhoSentItsReceipts |
| Bank account changes recorded; `Date` header | `PosTillApiTest`: whoeverChangesTheBankAccountIsRemembered, aDayAtTheTill |
| Closing takes its turn among sales; no deadlocks | `PosShiftCloseTest`: aCountHasItsTurnBeforeSalesThatCameLater, ofSalesRacingAClosingEachIsInTheVoucherOrLate, everythingThatHoldsAShiftAtOnceNeverDeadlocks |
| 20,000 receipts at most | `PosShiftCloseTest`.aTotalIsWholeOrThereIsNone closes with 20,001 and is refused |
| Limits of the price check (an ended promotion, a held-back sale) | Read: they say what the server cannot see |

### Electronic invoices

| Claim | Proof (`RetailInvoiceTest` where no class is named) |
| --- | --- |
| Every receipt gets one, with or without a provider; the sale does not wait | withoutAProviderSalesGoOnAndAreInvoicedOnceThereIsOne, aServiceThatIssuesInTheBackgroundIsAskedHowFarItIs |
| No second invoice after a timeout, a dead pod, or two pods at once | aProviderThatTimesOutAfterIssuingMakesNoSecondInvoice, theInvoiceOfAPodThatDiedIsTakenOverWhenItsClaimRunsOut, podsThatWorkAtOnceAskOnceForEachReceipt |
| Trial before approval | aProviderThatIssuesAgainWhenAskedAgainCannotBeApproved |
| Test invoices never count | anInvoiceOfTheTestEnvironmentIsNeverTakenForARealOne |
| `Unclear`, and who settles it | anInvoiceThatMayExistAtOneProviderIsNotAskedForAtAnother, anInvoiceThatMayExistIsSentAgainOnceAnAccountantSaysWhy, aRefusalSaysNothingAboutAnEarlierRequestThatMayHaveMadeAnInvoice, nobodyDecidesAnythingWhileARequestIsUnderWay |
| Entered from the portal | anInvoiceMadeInThePortalIsEnteredAndNothingIsSentAnyMore |
| One shop does not hold up others | aProviderThatDoesNotAnswerOneShopKeepsUpNoOther; `PartnerHttpLimitTest` |
| Returns in order; amounts unchanged | returnsCorrectTheInvoiceOneAfterTheOtherOnceItExists, theProviderGetsTheAmountsOfTheReceipt, salesAndReturnsWithDiscountsAndCombosAddUpToTheDong |
| Who reads what | aCashierReadsTheInvoicesOfTheirOwnReceiptsOnly, anAgentSeesNeitherTheBuyerNorWhatTheProviderSaidAboutThem, theReleaseBotSeesNoInvoice |
| Plugin of SePay: fractions, other days, 130 minutes, quota, buyer and amounts compared | SEPAY: whatTheServiceCannotExpressIsRefusedAndNeverRounded, aSaleOfAnotherDayIsRefusedButOneThatWasSentInTimeIsFollowed, aRequestThatWasNeverAnsweredIsLeftToAPersonAndNotSentAgain, aRequestThatFailedForWantOfQuotaGoesOutAgainAfterToppingUp, anInvoiceThatNamesAnotherBuyerIsReported |
| Credentials: each shop its own, none printed | everyShopInvoicesWithItsOwnAccountWhichNobodyGetsToSee; `PartnerSettingsTest` |
| Never talked to the real SePay; law not confirmed; limits | Statements of what is absent |

### Agents

| Claim | Proof (`PosAgentTest`) |
| --- | --- |
| Cashiers use none of the tools; tools follow permissions | toolsShowNobodyMoreThanTheyMayRead |
| Backtest is exact; 90 days and 10,000 receipts | aBacktestIsWhatOneWorksOutByHand, aBacktestEqualsWhatTillsWouldHaveCharged, thousandsOfSalesAreCutShortAndSaySo, argumentsThatMakeNoSenseAreRefusedBeforeAnythingIsCalculated |
| Margin only as a change; no costs, recipes or buyers | nothingAnAgentIsToldDependsOnWhatGoodsCost, anAgentLearnsNoRecipeAndNoPriceOfAnIngredient, anAgentLearnsNeitherWhoBoughtNorAnythingOfTheInvoice, whoeverMayReadCostsAndNobodyElseIsToldTheMargin |
| No approval by an agent, also with a manager's role; the mark stays | thereIsNoRouteByWhichAnAgentApproves, anAgentThatWasGivenAManagersRoleStillApprovesNothing, theMarkStaysAndTheBacktestSaysWhenItNoLongerFits |
| Shift facts, drawer untold while open | aShiftIsExplainedWithTheDocumentsBehindEveryFigure, anOpenShiftDoesNotTellWhatShouldBeInItsDrawer, whatShouldBeInTheDrawerIsNotSaidBeforeItIsCounted |
| Stock variance; review and later sales | aGapInTheStockComesWithTheSalesAndRecipesBehindIt, cancelledStockDocumentsAreShownWithWhatTheyTookBack, aPersonReviewsAShiftAndALaterSaleAsksForAnother, aSaleBeingSavedIsNotReviewedUnseen |
| Marking text does not stop a model from believing it | A limit; no model was asked |

### Till on the device and its screen

| Claim | Proof |
| --- | --- |
| Stored first, sent once, same request each time | JS "the number, the counter and the request are stored together…", "an answer that is lost after the server has saved…", "… random days, and every sale is on the server exactly once"; DAY |
| Two tabs, late sales, conflicts, one bad receipt holds up no other, reserved numbers | JS "two tabs never give out one number", "a sale for a shift that was closed meanwhile is sent as late…", "one refused sale needs attention…", "the number promised for a transfer…"; DAY |
| The clock | JS "a wrong clock charges the right price…", "a clock that was set back without a connection…" |
| Service worker, versions, unknown price rules | JS "the till opens without a connection…", "an open page keeps its version…", "a menu that this page cannot calculate is left alone…" |
| Sign-in, sessions, unsigned sales, tokens | `IamAccessTest`; JS "every sign-in asks for the password…", "a sale made while nobody was signed in…", "no token is ever stored beside the sales"; DAY |
| Buyer's details deleted once sent | JS "what a buyer enters for an invoice is sent, and forgotten…"; SCREEN "the buyer is not written to the device…" |
| Half an hour of waiting is counted | JS "somebody is told when receipts wait long…" |
| Screens: both languages, sizes, print, payment code, money received, returns, start failures | SCREEN (flows named after each); JS "both languages have the same texts…" |
| Not tried: Safari, iOS, devices, printer, screen reader, bank app | Listed as never tried |

### Scripts of the local stacks

| Claim | Proof |
| --- | --- |
| Reset asks, `YES=1`; wrong cluster and wrong port stop; variables of a second stack | CONTEXT |
| What ran on a new cluster on 26 December | log of the run by another agent (`k3d-pos.log`, exit 0); not run by me |

## docs/pos (.md, .vi.md)

| Claim | Proof |
| --- | --- |
| Setup in the guide's order, by the roles it names | SETUP; the rules behind each step are in the tables above |
| Roles, business day, currency, taxes, codes, accounts, recipes | `ErpCoreTest`, `PosSaleTest`.theBusinessDateIsTheDayInTheTenantsZone, `RecipeTest`, `StockDocumentsTest`, `PosShiftCloseTest` |
| HTTPS or localhost, and what the till says | SCREEN "start: an address that is not secure is told before anybody taps", "start: the same till at a secure address…" |
| Taps for a sale | SCREEN "a drink with two options in at most six taps"; SETUP counted 7 and 6 |
| A day at the till, without a connection, returns, closing | DAY; JS; SCREEN |
| Marked shifts | as under "Server side of the till" |
| Menu that goes to and fro marks a right sale | `PosTillApiTest`.aMenuThatChangesDuringTheShiftMarksNothing for the normal change; the to-and-fro case is read in `PriceCheck`, no test |
| Promotions by an agent, 403 on approval | `PosAgentTest`; DEMO step 7 |
| Café demo, its nine steps, its test invoices, Compose without them | logs `k3d-pos.log` and `pos-demo-invoice.log` of another agent; the script checks every figure itself |
| Demo data dated the day of the seed | `demo-cafe-history.mjs` and its output; DEMO step 7 finds 14 days of sales within the day |
| Invoices: cashier, status table, two ways out of Unclear | SCREEN "the tax code of a company is not taken without a name", "invoice: only a real one is shown with its number"; `RetailInvoiceTest` as above |
| Dates of the 8% and 10% rates | our reading of the law, with the accountant to confirm; not testable |

## docs/retail-invoices (.md, .vi.md)

| Claim | Proof |
| --- | --- |
| Values as files, per tenant and plugin; ends of lines ignored; read at each call; never printed | `PartnerSettingsTest` (all); `everyShopInvoicesWithItsOwnAccountWhichNobodyGetsToSee` |
| The command that makes the Secret | first half run by me with `--dry-run=client` and no cluster: the three keys are right. Applying it on a cluster was not run |
| No default environment; a change of account or environment makes `Unclear`; a new secret does not | SEPAY theSecretIsInNoMessageAndProductionHasToBeChosen, whereCallsGoChangesWithTheEnvironmentAndTheAccessButNotWithTheSecret; anInvoiceUnderWayIsNotAskedForWithAnotherAccountOrEnvironment |
| After a change of provider, account or environment, or without a provider, a request stays under way a little over two hours after the last call, then `Unclear` | whatAFormerProviderMayHaveIssuedIsLeftToAPersonWhenThereIsNoProvider (not yet at 128 minutes, done at 131), anInvoiceUnderWayIsNotAskedForWithAnotherAccountOrEnvironment |
| Approval: three trial receipts, two repeated | Read in `RetailInvoiceSlot.trial`; aProviderThatIssuesAgainWhenAskedAgainCannotBeApproved |
| Reason codes and lists | SEPAY symbolsAndStoresComeFromTheAccount, invoicesWaitForAnAccountThatCannotIssueAndGoOutByThemselvesAfterwards, onlyAnswersKnownToHaveMadeNoInvoiceAreRefusals; anAccountantFindsWhatHasNoInvoiceByReasonAndDecidesOnTheDate |
| `to_check` | SEPAY anInvoiceThatDiffersFromItsReceiptIsReported, anInvoiceWhoseAmountsSepayDoesNotSayIsReported, anInvoiceThatNamesAnotherBuyerIsReported |
| Another date, one or a day | anAccountantGivesTheInvoicesOfAWholeDayAnotherDate |
| Entered by hand, numbers unique, dates possible | whatIsEnteredByHandHasADateThatCanBeAndTheBuyerThatWasSent, peopleWhoEnterOneNumberAtTheSameMomentDoNotBothSucceed |
| Who decides | neitherAStoreManagerNorAnAiMayReleaseAnInvoiceOrDecideOnItsDate |
| An approved plugin could read every shop's values | Read: Tier 1 is no sandbox (`SECURITY.md`) |
| What SePay does, kinds of invoice, Decree 254/2026 | public pages read on 25 December 2026; marked as our reading; nothing tried |

## docs/benchmark.md section 7

| Claim | Proof |
| --- | --- |
| All tables, machine, load, swap, containers | `scripts/bench/pos/results/m1pro-10c-32g-20261226/`: report.md, machine.txt, raw.json; compared line by line. Measured at 6d26d93, not repeated at the head |
| Why 8 tills are no faster than 4 | the page itself says it is not proven |

## Other pages

| Page | Claim | Proof |
| --- | --- | --- |
| docs/roadmap | the point of sale sells without a connection, takes stock, posts shifts | DAY, `PosSaleTest`, `PosShiftCloseTest` |
| docs/blueprint/erp | the DocTypes that run | the YAML files of `erp-core`, `erp-stock`, `pos`; `ErpCoreTest`, `StockDocumentsTest`, `RecipeTest` |
| docs/README | the pages and their content | link check |
| AGENTS.md, CONTRIBUTING.md maps | modules and plugins | the folders; `scripts/build-plugins.sh` |
| docs/plugin-tiers | plugin list and commands | the folders; `plugins-test.log` of another agent |

## Had no proof or was out of date, and is corrected

1. The share of carts with a better price (1.9% to 6.8%, 9,000 and 60,000 VND) and of added lines that cost more (0.21%): measured once, with a program that is not in the repository. The figures are out; the limit stays. The comment in `MenuPriceBook` still has the first ones.
2. "About 38 KB for 300 items": no test holds that figure. Now "below 60 KB", which a test checks.
3. "167 shared cases" and "180 tests": numbers that grow old, taken out.
4. The maps did not name the invoices or their plugin; docs/blueprint/erp neither.
5. docs/retail-invoices: "what is missing is removed from the Secret" was no longer true for the entry that `make k3d-up` makes for `demo-cafe`.

6. "Close every shift before the upgrade" and two limits about earlier versions of registers and shifts: no released version has any. Taken out.
7. README called Astra ERP wholly future and did not link to the guide. Corrected, with what is not built.
8. The upgrade notes lacked V10, V11 and V13. Added; another agent added the new roles in 7fb16e2: `TenantMembersTest`: aTenantFromBeforeARoleGetsItWithTheFirstPersonWhoNeedsIt, peopleAddedAtOnceShareOneGroup (a real Keycloak; in the full suite). another agent also tried it from v0.1.0 to 8596435: the old tenant added both people and ran a day at the till. Exception for tenants with SCIM: in the text since 6c57fc4, with a test by `sales` against a real Keycloak (tenant globex; in the full suite); not tried on a tenant from a real upgrade.

`docs/tour.md` says 180 tests of version 0.1.0 on 23 December: a dated statement about a release, left as it is.

## Has no test, and stays in the documents as it is

1. The upgrade from 0.1.0: tried once by another agent on Compose with the demo data (`upgrade-010.log`, exit 0: upgrade, back with `*:future`, dump restored, the till in an old tenant); no test repeats it, and no real data was upgraded. The client `astra-pos` added by hand: not tried. The page says both. V12 alone has `LedgerMonthsMigrationTest`. The new check of Int, Float and Check values has `FieldTypeTest`: aCheckIsTrueOrFalseOrEmpty, anIntIsAWholeNumberThatFitsALong, anOldWrongValueStaysUntilSomebodyChangesIt, anOldWrongValueDoesNotStopTheLifecycle.
2. Reason codes `no-account`, `several-accounts`, `not-issued` and `request-unknown`: no test names them; the code has them.
3. The limit of 1,000 receipts in one `PosInvoiceDate`: read (`PosInvoiceDateHook.MOST`).
4. The Secret on a cluster by hand, and how fast Kubernetes brings a change into a pod.
5. The demo with `make dev`, an older cluster, `make k3d-down`, and stopping at a wrong cluster on a real cluster. The documents say so.
6. Everything about the real SePay, and the law. The documents say so.
7. The first run of the shop's setup through Desk (SETUP) can be repeated only with a script outside the repository.
8. A menu that returns to an older version and changes again before the sale arrives marks a sale whose price was right: described in `PriceCheck`, no test.
9. "Money given back leaves no record": an absence; read.

## docs/internationalisation: upgrade notes on field values

A wrong default stops the start: run by me against the compiled `DocTypeLoader` (`pos-docs-tools/dt`): `"true"` in quotes and `1` for a Check are refused with the file and the field in the message; `true` and unquoted `yes` load. `DocTypeRegistry` loads every DocType while the server starts and lets the error through (read). The `grep` was tried on a sample. An overlay's wrong default is only logged: `FieldTypeTest`.anOldOverlayWithAWrongDefaultLosesOnlyThatDefault.

## Demo users left by the realm script

| Claim | Proof |
| --- | --- |
| The command lists them; removal in the order given leaves no demo user, client or group; a real person with a demo name keeps account and password; the safe script brings nothing back | `pos-docs-tools/demo-users/run.sh`, `out2.log`: a throwaway Keycloak, the old script of 249ab50^, through the admin API and not by hand in the console |
| Accounts from the demo SSO are called `acme-corp.linh` and so on | `SamlBrokerTest` (linh; in the full suite) |
| A server restarted with a new secret for `astra-server` works | not tried; only that Keycloak refuses the old secret |
