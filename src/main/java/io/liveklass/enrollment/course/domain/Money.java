package io.liveklass.enrollment.course.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;
import java.util.regex.Pattern;

@Embeddable
public class Money {

    public static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000.00");
    private static final Pattern CURRENCY_CODE = Pattern.compile("[A-Z]{3}");

    @Column(name = "price_amount", precision = 19, scale = 2, nullable = false)
    private BigDecimal amount;

    @Column(name = "currency_code", length = 3, nullable = false)
    private String currencyCode;

    protected Money() {
    }

    private Money(BigDecimal amount, String currencyCode) {
        this.amount = amount;
        this.currencyCode = currencyCode;
    }

    public static Money of(String amount, String currencyCode) {
        Objects.requireNonNull(amount, "amount must not be null");
        try {
            return of(new BigDecimal(amount), currencyCode);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("price.amount must be a decimal string", exception);
        }
    }

    public static Money of(BigDecimal amount, String currencyCode) {
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(currencyCode, "currency must not be null");
        if (!CURRENCY_CODE.matcher(currencyCode).matches()) {
            throw new IllegalArgumentException("price.currency must be an uppercase ISO 4217 code");
        }

        Currency currency;
        try {
            currency = Currency.getInstance(currencyCode);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("price.currency is not a recognized ISO 4217 code", exception);
        }

        int minorUnits = currency.getDefaultFractionDigits();
        if (minorUnits < 0 || minorUnits > 2) {
            throw new IllegalArgumentException("price.currency is not supported with two-decimal storage");
        }

        int meaningfulScale = Math.max(0, amount.stripTrailingZeros().scale());
        if (meaningfulScale > 2 || meaningfulScale > minorUnits) {
            throw new IllegalArgumentException("price.amount has more fractional digits than the currency supports");
        }
        if (amount.signum() < 0 || amount.compareTo(MAX_AMOUNT) > 0) {
            throw new IllegalArgumentException("price.amount is outside the supported range");
        }

        return new Money(amount.setScale(2, RoundingMode.UNNECESSARY), currencyCode);
    }

    public BigDecimal amount() {
        return amount;
    }

    public String currencyCode() {
        return currencyCode;
    }

    public boolean isFree() {
        return amount.signum() == 0;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Money money)) {
            return false;
        }
        return amount.equals(money.amount) && currencyCode.equals(money.currencyCode);
    }

    @Override
    public int hashCode() {
        return Objects.hash(amount, currencyCode);
    }
}
