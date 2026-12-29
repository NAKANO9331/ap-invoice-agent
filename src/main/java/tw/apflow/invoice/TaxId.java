package tw.apflow.invoice;

/** 統一編號檢查碼。財政部已將整除條件由 10 改為 5；第 7 碼為 7 時有兩種合法加總。 */
public final class TaxId {
    private static final int[] WEIGHT = {1, 2, 1, 2, 1, 2, 4, 1};

    private TaxId() {}

    public static boolean isValid(String id) {
        if (id == null || !id.matches("[0-9]{8}")) return false;
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            int p = (id.charAt(i) - '0') * WEIGHT[i];
            sum += p / 10 + p % 10;
        }
        return sum % 5 == 0 || (id.charAt(6) == '7' && (sum + 1) % 5 == 0);
    }
}
