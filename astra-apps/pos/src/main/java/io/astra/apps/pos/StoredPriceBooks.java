package io.astra.apps.pos;

import io.astra.spi.doc.DocumentService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.Optional;

/** Reads price books back from the documents they are kept in. */
@ApplicationScoped
public class StoredPriceBooks implements PriceBooks {

    @Inject DocumentService docs;

    @Override
    public Optional<PriceBook> version(String version) {
        if (version == null) return Optional.empty();
        return docs.get(PosPriceBookHook.DOCTYPE, version).map(book -> new MenuPriceBook(version, (Map<?, ?>) book.get("content"), docs));
    }
}
