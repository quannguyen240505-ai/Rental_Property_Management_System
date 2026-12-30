package com.rental.billing;
import com.rental.billing.config.IntegerMoneyConfiguration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
class IntegerMoneyConfigurationTest {
    record Amount(Long amount) {}
    private JsonMapper mapper() {
        var builder=JsonMapper.builder();
        new IntegerMoneyConfiguration().integerMoneyCustomizer().customize(builder);
        return builder.build();
    }
    @Test void rejectsFractionalVndRatherThanTruncating() {
        assertThrows(Exception.class,()->mapper().readValue("{\"amount\":3500.5}",Amount.class));
    }
    @Test void preservesWholeVnd() throws Exception {
        assertEquals(1800000L,mapper().readValue("{\"amount\":1800000}",Amount.class).amount());
    }
}
