// What goes wrong at a till. A TillError is all that the screen ever sees; the others say what happened on the way.
import { text } from './till-texts.js';

export class TillError extends Error {
  /** @param {string} [message] the sentence of the server; without it the till's own in {@code language} */
  constructor(code, params = {}, language = 'vi', message) {
    super(message || text(language, code, params));
    this.name = 'TillError';
    this.code = code;
    this.params = params;
  }
}

/** Nobody knows whether the request arrived: no answer, or one that does not come from Astra. */
export class Unreachable extends Error { }

/** The request was not carried out, because whoever it is made for has to sign in first. */
export class SignInNeeded extends Error { }

/** The device could not store something; nothing of that transaction is there. */
export class StorageFailed extends Error { }

/** The server's answer to a request that it did not carry out. */
export class Refused extends Error {
  constructor(answer) {
    super(answer.code || `HTTP ${answer.status}`);
    this.answer = answer;
  }
}
