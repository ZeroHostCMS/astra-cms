package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** An account that sales are posted to cannot become an inventory account: see {@link PosAccountsHook}. */
@ApplicationScoped
public class InventoryAccountsRuleHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return Pos.ACCOUNTS; }

    @Override
    public void beforeSave(Document settings) {
        Set<String> next = PosAccountsHook.inventoryAccounts(settings);
        if (settings.name() != null) {
            if (docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).map(PosAccountsHook::inventoryAccounts).orElseThrow().containsAll(next)) return;   // hold up nobody
            // Whoever saves PosAccounts holds this shared until they commit, so what is read next is final.
            docs.lock(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME, LockMode.EXCLUSIVE);
        }
        docs.get(PosAccountsHook.DOCTYPE, PosAccountsHook.NAME).ifPresent(pos -> {
            List<Message> errors = PosAccountsHook.TYPES.keySet().stream().map(pos::getString).filter(Objects::nonNull).distinct().filter(next::contains)
                    .map(account -> Message.of("pos.accounts.used-by-sales", "account", account)).toList();
            if (!errors.isEmpty()) throw DocValidationException.of(errors);
        });
    }
}
