package io.astra.apps.hrm;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/** An assignment pays an employee by a submitted structure on a positive base, one assignment per start date. */
@ApplicationScoped
public class AssignmentHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return "SalaryStructureAssignment"; }

    @Override
    public void beforeSave(Document a) {
        a.set("employee_name", EmployeeHook.require(docs, a).getString("employee_name"));
        Values.requireDate(a, "from_date");
        if (Values.money(a, "base").signum() <= 0) throw DocValidationException.of("hrm.assignment.base-not-positive");
        String code = a.getString("salary_structure");
        Document structure = docs.get("SalaryStructure", code)
                .orElseThrow(() -> DocValidationException.of("hrm.assignment.structure-not-found", "structure", code));
        if (structure.docstatus() != 1) throw DocValidationException.of("hrm.structure.not-submitted", "structure", code);
    }

    @Override
    public void onSubmit(Document a) {
        docs.find("SalaryStructureAssignment", Map.of("employee", a.getString("employee"), "docstatus", "1"), 500).stream()
                .filter(other -> a.getString("from_date").equals(other.getString("from_date")))
                .findFirst()
                .ifPresent(other -> {
                    throw DocValidationException.of("hrm.assignment.duplicate", "employee", a.getString("employee"), "assignment", other.name(), "date", a.getString("from_date"));
                });
    }
}
