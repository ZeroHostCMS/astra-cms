package io.astra.kernel.i18n;

import io.astra.spi.i18n.LocalizedException;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Answers every refusal that knows its status and message, whichever module raised it. */
@Provider
public class LocalizedExceptionMapper implements ExceptionMapper<LocalizedException> {

    @Inject ErrorBody errors;

    @Override
    public Response toResponse(LocalizedException e) {
        return errors.response(e);
    }
}
