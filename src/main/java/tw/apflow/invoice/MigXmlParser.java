package tw.apflow.invoice;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.*;

/**
 * 解析 MIG 4.0 的 A0101（B2B 交換）與 F0401（平台存證）發票。
 * 這裡只讀取對帳所需欄位，不等於完整的 MIG／XSD 合規驗證。
 */
@Component
public class MigXmlParser {
    public InvoiceData parse(byte[] xml) {
        try {
            var f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            // 外部檔案不可信：禁用 DTD，避免 XXE 與實體膨脹攻擊
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            var builder = f.newDocumentBuilder();
            builder.setErrorHandler(null);
            Element root = builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
            if (!"Invoice".equals(root.getLocalName())) throw new IllegalArgumentException("根元素必須是 Invoice");

            Element main = child(root, "Main"), amount = child(root, "Amount");
            Element seller = child(main, "Seller"), buyer = child(main, "Buyer");
            var lines = new ArrayList<InvoiceData.Line>();
            for (Element p : children(child(root, "Details"), "ProductItem")) {
                lines.add(new InvoiceData.Line(text(p, "Description"), optional(p, "Unit"),
                        number(p, "Quantity"), number(p, "UnitPrice"), number(p, "Amount")));
            }
            // F0401 把應稅、免稅、零稅率銷售額分開；A0101 只有 SalesAmount
            BigDecimal sales = number(amount, "SalesAmount")
                    .add(optionalNumber(amount, "FreeTaxSalesAmount"))
                    .add(optionalNumber(amount, "ZeroTaxSalesAmount"));
            return new InvoiceData(text(main, "InvoiceNumber"),
                    LocalDate.parse(text(main, "InvoiceDate"), DateTimeFormatter.BASIC_ISO_DATE),
                    text(seller, "Identifier"), text(seller, "Name"), text(buyer, "Identifier"),
                    optional(main, "RelateNumber"), sales, text(amount, "TaxType"), number(amount, "TaxRate"),
                    number(amount, "TaxAmount"), number(amount, "TotalAmount"), lines);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("無法解析發票 XML：" + e.getMessage(), e);
        }
    }

    private static List<Element> children(Element parent, String name) {
        var out = new ArrayList<Element>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element e && name.equals(e.getLocalName())) out.add(e);
        return out;
    }

    private static Element child(Element parent, String name) {
        var c = children(parent, name);
        if (c.size() != 1) throw new IllegalArgumentException("欄位 " + name + " 應出現一次，實際 " + c.size() + " 次");
        return c.getFirst();
    }

    private static String text(Element parent, String name) { return child(parent, name).getTextContent().strip(); }

    private static String optional(Element parent, String name) {
        if (children(parent, name).isEmpty()) return null;
        String s = text(parent, name);
        return s.isEmpty() ? null : s;
    }

    private static BigDecimal number(Element parent, String name) {
        try {
            return new BigDecimal(text(parent, name)).stripTrailingZeros();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("欄位 " + name + " 不是數字");
        }
    }

    private static BigDecimal optionalNumber(Element parent, String name) {
        return optional(parent, name) == null ? BigDecimal.ZERO : number(parent, name);
    }
}
