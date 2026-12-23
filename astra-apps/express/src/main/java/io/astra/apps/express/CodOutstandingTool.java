package io.astra.apps.express;

import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** MCP tool: COD the company still owes each shop, straight from the ledger (credit balance of 3388). */
@ApplicationScoped
public class CodOutstandingTool implements McpTool {

    @Inject DocumentService docs;
    @Inject GeneralLedger ledger;
    @Inject TenantProfile tenant;

    @Override public String name() { return "cod_outstanding"; }

    @Override public String description() {
        return "Cash-on-delivery collected for shops but not yet paid out to them, per customer, from the general ledger, in the tenant's base currency.";
    }

    @Override public Map<String, Object> inputSchema() {
        return Map.of("type", "object", "properties",
                Map.of("customer", Map.of("type", "string", "description", "customer code; omit for every customer")));
    }

    @Override public List<String> reads() { return List.of("Customer", "Account"); }

    @Override public Object call(Map<String, Object> arguments) {
        Object only = arguments.get("customer");
        return docs.find("Customer", Map.of(), 200).stream()
                .filter(c -> only == null || c.name().equals(only.toString()))
                .map(c -> {
                    Money owed = Money.rounded(ledger.balance(Accounts.COD_PAYABLE, c.name()).negate(), tenant.baseCurrency());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("customer", c.name());
                    m.put("customer_name", c.getString("customer_name"));
                    m.put("cod_owed_" + owed.currency().getCurrencyCode().toLowerCase(Locale.ROOT), owed.amount());
                    return owed.signum() == 0 ? null : m;
                })
                .filter(Objects::nonNull)
                .toList();
    }
}
