package tw.apflow.match;

import java.math.BigDecimal;

public record Finding(Integer lineSeq, Code code, Severity severity, String message, BigDecimal expected, BigDecimal actual) {
    /** INFO 僅提示；REVIEW 可由核准人附理由放行；BLOCK 任何人都不能放行。 */
    public enum Severity { INFO, REVIEW, BLOCK }

    public enum Code {
        SELLER_TAX_ID_INVALID, SUPPLIER_UNKNOWN, BUYER_MISMATCH, FUTURE_DATE,
        PO_MISSING, PO_NOT_FOUND, PO_SUPPLIER_MISMATCH, PO_CLOSED,
        LINE_AMOUNT_MISMATCH, NON_POSITIVE_LINE, SALES_SUM_MISMATCH, TAX_TYPE_UNSUPPORTED, TAX_RATE_INVALID,
        TAX_AMOUNT_MISMATCH, TOTAL_MISMATCH,
        ITEM_UNMAPPED, UNIT_MISMATCH, PRICE_OVER_PO, PRICE_UNDER_PO, QTY_OVER_RECEIVED, QTY_OVER_ORDERED,
        SAME_NUMBER_OTHER_PERIOD, POSSIBLE_DUPLICATE
    }
}
