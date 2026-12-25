// The till without its screen: signing in, the shift, the price book, receipts and the outbox. The screen (app.js) uses
// only what is described here, shows `till.state`, and never talks to the server, IndexedDB or the service worker itself.
//
// Money is a whole number of the smallest unit of the book's currency everywhere in this file (a dong, a cent).

/**
 * @typedef {Object} CartLine
 * @property {string} row       identifies the line in its receipt; made by the screen, kept while the line is edited
 * @property {string} item      item code
 * @property {number} qty       whole pieces, 1 to 10,000
 * @property {string[]} options chosen options written `<group>:<option>`, for example `SIZE:L`
 *
 * @typedef {Object} Priced     what pricing.js returns
 * @property {number} total
 * @property {number} discount
 * @property {number} tax
 * @property {{row: string, unitPrice: number, discount: number, net: number, promotion: ?string, taxRate: ?string, tax: number}[]} lines
 *
 * @typedef {Object} Payment
 * @property {'Cash'|'VietQR'} method
 * @property {number} amount      its share of the total
 * @property {number} [tendered]  cash handed over; the change is tendered less amount
 * @property {boolean} [confirmed] for VietQR: a person says they have seen the transfer
 *
 * @typedef {Object} Buyer        only for a customer who wants an invoice in their name; every value is optional
 * @property {string} [name]
 * @property {string} [taxCode]
 * @property {string} [address]
 * @property {string} [email]
 *
 * @typedef {Object} Receipt      a sale or a return as the screen shows and prints it
 * @property {string} id          UUIDv7
 * @property {string} printedNumber
 * @property {'Sale'|'Return'} kind
 * @property {string} time        ISO 8601 with offset
 * @property {string} cashier
 * @property {'waiting'|'sent'|'attention'|'blocked'} sync   blocked: waits until its cashier signs in again
 * @property {?TillError} error   why it needs attention
 * @property {boolean} late       sent after its shift was closed
 * @property {(CartLine & {title: string, optionTitles: string[], unitPrice: number, discount: number, net: number, promotionTitle: ?string, taxRate: ?string, tax: number})[]} lines
 * @property {number} total
 * @property {number} discount
 * @property {number} tax
 * @property {(Payment & {change: number})[]} payments
 * @property {?{status: string, number: ?string, lookup: ?string}} invoice   once the server has told about it
 *
 * @typedef {Object} TillState    a frozen snapshot; a new one is made for every change
 * @property {'starting'|'signed-out'|'no-register'|'no-shift'|'selling'|'counting'} phase
 * @property {boolean} online     the server answered lately; not navigator.onLine
 * @property {?{id: string, name: string, tenant: string, tenants: string[], roles: string[], manager: boolean}} user
 * @property {boolean} signInNeeded   selling goes on, sending waits for the cashier of the shift
 * @property {?{name: string, title: string, takesCash: boolean, takesVietqr: boolean}} register   the one this device is bound to
 * @property {?{name: string, title: string, address: string}} store
 * @property {?{legalName: string, taxCode: string, address: string}} company
 * @property {?{bin: string, account: string, holder: string}} bank    where VietQR payments go; null: no VietQR
 * @property {?{name: string, cashier: string, businessDate: string, openedAt: string, openingCash: number, counts: number}} shift
 * @property {?{version: string, fetchedAt: string, old: boolean, currency: string, groups: {code: string, title: string}[],
 *   items: Object[], modifiers: Object[], promotions: Object[]}} book   as in the price book; old: fetched more than 24 hours ago
 * @property {{waiting: number, attention: number, others: {cashier: string, count: number}[]}} outbox   others: unsent sales of other cashiers on this device
 * @property {boolean} storageSafe   the browser promised not to clear our data
 * @property {boolean} sends         this tab is the one that sends
 *
 * @typedef {Object} TillError    what every method throws; `message` is ready to show in the current language
 * @property {string} code        a code of the server, or one of `till.offline`, `till.sign-in`, `till.outbox-not-empty`,
 *                                `till.storage-failed`, `till.wrong-phase`, `till.unexpected`
 * @property {Object} params
 * @property {string} message
 *
 * @typedef {Object} Till         an EventTarget; `change` is dispatched after `state` was replaced
 * @property {TillState} state
 * @property {(language: 'vi'|'en') => void} setLanguage
 * @property {(tenant?: string) => Promise<void>} signIn          leaves the page for the identity provider
 * @property {() => Promise<void>} signOut                        never touches unsent sales
 * @property {(tenant: string) => Promise<void>} chooseTenant
 * @property {() => Promise<{name: string, title: string, store: string, bound: boolean, boundHere: boolean}[]>} registers
 * @property {(register: string) => Promise<void>} bindRegister   a manager; the others get the server's refusal
 * @property {(shift: {openingCash: number}) => Promise<void>} openShift
 * @property {(lines: CartLine[], at?: Date) => Priced} price     at once and without a connection; throws a TillError with the code of the rule that is broken
 * @property {(sale: {lines: CartLine[], payments: Payment[], buyer?: Buyer}) => Promise<Receipt>} sell   resolves when the sale is stored on the device, not when it is sent
 * @property {(query?: {text?: string, limit?: number}) => Promise<Receipt[]>} receipts   newest first: of this device, and of the server when it can be reached; text is searched in the printed number
 * @property {(id: string) => Promise<Receipt>} receipt
 * @property {(back: {original: string, lines: {row: string, qty: number, restock?: boolean}[]}) => Promise<Receipt>} previewReturn   what the server would give back; saves nothing that counts
 * @property {(back: {original: string, lines: {row: string, qty: number, restock?: boolean}[], payments: Payment[]}) => Promise<Receipt>} giveBack   a manager, online
 * @property {() => Promise<void>} startCounting                  stops selling; needs a connection and an empty outbox of this cashier
 * @property {() => void} stopCounting                            selling goes on; a count that was saved becomes void with the next receipt
 * @property {(cash: number) => Promise<{countsLeft: ?number}>} count   null: a manager, who has no limit
 * @property {() => Promise<{expected: number, counted: number, difference: number, sales: number, returns: number, cash: number, vietqr: number, late: number, drafts: number}>} closeShift
 * @property {() => Promise<void>} sync                           tries at once instead of at the next turn
 * @property {(id: string) => Promise<void>} retry                a receipt that needs attention
 * @property {(cashier: string) => Promise<{sent: number, left: number}>} sendFor   a manager sends the unsent sales of a cashier who does not come back
 */

/**
 * @returns {Promise<EventTarget & Till>}
 */
export async function createTill() {
  throw new Error('not built yet');
}
