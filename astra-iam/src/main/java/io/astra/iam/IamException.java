package io.astra.iam;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;

/** An IAM request that cannot be honoured, carrying the HTTP status to answer with. */
public class IamException extends LocalizedException {

    IamException(int status, Message message) {
        super(status, message);
    }

    static IamException badRequest(Message message) { return new IamException(400, message); }
    static IamException forbidden(Message message) { return new IamException(403, message); }
    static IamException notFound(Message message) { return new IamException(404, message); }
    static IamException conflict(Message message) { return new IamException(409, message); }
}
