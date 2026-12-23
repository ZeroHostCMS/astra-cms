package io.astra.apps.hrm;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A structure lists existing components: earnings under {@code earnings}, deductions under {@code deductions},
 * each once. An amount on a row overrides a Fixed component's own amount for this structure.
 */
@ApplicationScoped
public class SalaryStructureHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return "SalaryStructure"; }

    @Override
    public void beforeSave(Document structure) {
        List<Message> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (Values.rows(structure, "earnings").isEmpty()) errors.add(Message.of("hrm.structure.no-earning"));
        check(structure, "earnings", "Earning", seen, errors);
        check(structure, "deductions", "Deduction", seen, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private void check(Document structure, String field, String type, Set<String> seen, List<Message> errors) {
        for (Map<String, Object> row : Values.rows(structure, field)) {
            String abbr = row.get("component").toString();
            if (!seen.add(abbr)) errors.add(Message.of("hrm.structure.component-repeated", "field", field, "component", abbr));
            var component = docs.get("SalaryComponent", abbr);
            if (component.isEmpty()) {
                errors.add(Message.of("hrm.structure.component-not-found", "field", field, "component", abbr));
                continue;
            }
            if (!type.equals(component.get().getString("component_type"))) {
                errors.add(Message.of("hrm.structure.wrong-type", "field", field, "component", abbr, "type", "Earning".equals(type) ? Message.of("hrm.type.earning") : Message.of("hrm.type.deduction")));
            }
            if (row.get("amount") != null) {
                if (!"Fixed".equals(component.get().getString("calculation"))) {
                    errors.add(Message.of("hrm.structure.amount-calculated", "field", field, "component", abbr, "calculation", component.get().getString("calculation")));
                } else if (!(Values.number(row.get("amount")) >= 0)) {
                    errors.add(Message.of("hrm.structure.amount-invalid", "field", field, "component", abbr));
                }
            }
        }
    }
}
