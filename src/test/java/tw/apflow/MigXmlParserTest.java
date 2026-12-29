package tw.apflow;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tw.apflow.invoice.*;

class MigXmlParserTest {
    static final String XML = """
            <Invoice xmlns="urn:test"><Main><InvoiceNumber>AB12345678</InvoiceNumber><InvoiceDate>20261201</InvoiceDate><InvoiceTime>10:00:00</InvoiceTime>
            <Seller><Identifier>04595257</Identifier><Name>測試文具行</Name></Seller><Buyer><Identifier>12345675</Identifier><Name>買方</Name></Buyer>
            <RelateNumber>PO-1</RelateNumber><InvoiceType>07</InvoiceType></Main>
            <Details><ProductItem><Description>影印紙</Description><Quantity>10</Quantity><Unit>包</Unit><UnitPrice>90.0000000</UnitPrice><TaxType>1</TaxType><Amount>900</Amount><SequenceNumber>1</SequenceNumber></ProductItem></Details>
            <Amount><SalesAmount>900.0000000</SalesAmount><FreeTaxSalesAmount>0</FreeTaxSalesAmount><ZeroTaxSalesAmount>0</ZeroTaxSalesAmount><TaxType>1</TaxType><TaxRate>0.05</TaxRate><TaxAmount>45</TaxAmount><TotalAmount>945</TotalAmount></Amount></Invoice>""";

    InvoiceData parse(String s) { return new MigXmlParser().parse(s.getBytes(StandardCharsets.UTF_8)); }

    @Test void parsesInvoice() {
        var d = parse(XML);
        assertThat(d.poNo()).isEqualTo("PO-1");
        assertThat(d.salesAmount()).isEqualByComparingTo("900");
        assertThat(d.lines()).hasSize(1);
    }

    @Test void rejectsExternalEntities() {
        String evil = "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>" + XML.replace("測試文具行", "&e;");
        assertThatThrownBy(() -> parse(evil)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DOCTYPE");
    }

    @Test void missingFieldIsReported() {
        assertThatThrownBy(() -> parse(XML.replace("<TaxAmount>45</TaxAmount>", ""))).hasMessageContaining("TaxAmount");
    }
}
