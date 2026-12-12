package com.virtualoffice.usage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class Pricing {
    public record Price(BigDecimal input, BigDecimal output, BigDecimal cacheRead) { }

    private static final Logger log = LoggerFactory.getLogger(Pricing.class);
    private static final BigDecimal MTOK = BigDecimal.valueOf(1_000_000);

    private final Map<String, Price> prices;

    Pricing(Environment env) {
        prices = Binder.get(env).bind("app.pricing", Bindable.mapOf(String.class, Price.class)).orElse(Map.of());
    }

    public BigDecimal cost(String model, long in, long out, long cacheRead) {
        if (model == null || !model.startsWith("anthropic:")) return BigDecimal.ZERO.setScale(4);
        var p = prices.get(model.substring("anthropic:".length()));
        if (p == null) {
            log.warn("No price for model {}: usage recorded at cost 0", model);
            return BigDecimal.ZERO.setScale(4);
        }
        return per(p.input(), in).add(per(p.output(), out)).add(per(p.cacheRead(), cacheRead))
                .divide(MTOK, 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal per(BigDecimal price, long tokens) {
        return price == null ? BigDecimal.ZERO : price.multiply(BigDecimal.valueOf(tokens));
    }
}
