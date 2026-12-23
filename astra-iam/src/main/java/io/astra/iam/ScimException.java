package io.astra.iam;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;

/**
 * A SCIM request that cannot be honoured, rendered as an RFC 7644 section 3.12 error: HTTP status,
 * optional {@code scimType} keyword and a human-readable detail.
 */
public class ScimException extends LocalizedException {

    private final String scimType;

    ScimException(int status, String scimType, Message detail) {
        super(status, detail);
        this.scimType = scimType;
    }

    static ScimException invalidSyntax(Message detail) { return new ScimException(400, "invalidSyntax", detail); }
    static ScimException invalidFilter(Message detail) { return new ScimException(400, "invalidFilter", detail); }
    static ScimException invalidValue(Message detail) { return new ScimException(400, "invalidValue", detail); }
    static ScimException invalidPath(Message detail) { return new ScimException(400, "invalidPath", detail); }
    static ScimException noTarget(Message detail) { return new ScimException(400, "noTarget", detail); }
    static ScimException mutability(Message detail) { return new ScimException(400, "mutability", detail); }
    static ScimException uniqueness(Message detail) { return new ScimException(409, "uniqueness", detail); }
    static ScimException unauthorized(Message detail) { return new ScimException(401, null, detail); }
    static ScimException forbidden(Message detail) { return new ScimException(403, null, detail); }
    static ScimException notFound(Message detail) { return new ScimException(404, null, detail); }
    static ScimException notImplemented(Message detail) { return new ScimException(501, null, detail); }

    /** The RFC 7644 {@code scimType} keyword, or {@code null} when the status alone says it. */
    public String scimType() { return scimType; }
}
