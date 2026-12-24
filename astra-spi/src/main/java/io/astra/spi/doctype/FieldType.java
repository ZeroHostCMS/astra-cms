package io.astra.spi.doctype;

/** Field types a DocType can declare. Mirrors the vocabulary in the README; extended over time. */
public enum FieldType {
    DATA,       // short text
    TEXT,       // long text
    INT,
    FLOAT,
    CURRENCY,
    CURRENCY_CODE, // ISO 4217 code; "CurrencyCode" in YAML. Left empty it becomes the tenant's base currency
    CHECK,      // boolean
    DATE,
    DATETIME,
    SELECT,     // one of options
    LINK,       // reference to another DocType by name
    TABLE,      // rows of a DocType declared kind: child, stored inside the document
    JSON,       // free-form object
    ATTACH      // a file, base64-encoded (for example a tenant's WebAssembly module)
}
