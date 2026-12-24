package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.List;

/** A menu section keeps the code that items refer to it by. */
@ApplicationScoped
public class ItemGroupHook implements DocLifecycleHook {

    @Override
    public String doctype() { return "ItemGroup"; }

    @Override
    public void beforeSave(Document doc) {
        List<Message> errors = new ArrayList<>();
        Masters.requireSameCode(doc, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
