package io.liveklass.enrollment.course.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void normalizesSupportedMoneyToTwoDecimalPlaces() {
        Money money = Money.of("19.9", "USD");

        assertThat(money.amount()).isEqualByComparingTo(new BigDecimal("19.90"));
        assertThat(money.amount().scale()).isEqualTo(2);
        assertThat(money.currencyCode()).isEqualTo("USD");
    }

    @Test
    void recognizesFreePrice() {
        assertThat(Money.of("0", "KRW").isFree()).isTrue();
    }

    @Test
    void rejectsSilentRoundingAndCurrencyMinorUnitViolations() {
        assertThatThrownBy(() -> Money.of("1.001", "USD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of("1.10", "JPY"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsupportedThreeDecimalCurrenciesAndOutOfRangeAmounts() {
        assertThatThrownBy(() -> Money.of("1.000", "BHD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of("-0.01", "USD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of("1000000000.01", "USD"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
