package br.ufs.simulador_bolsa.simulation;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import br.ufs.simulador_bolsa.orders.OrderService;
import br.ufs.simulador_bolsa.orders.OrderSide;
import br.ufs.simulador_bolsa.orders.OrderStatus;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:demo_auto;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        "market.simulation.order-delay-ms=3600000"
})
@ActiveProfiles({"demo-auto", "simulation"})
class AutomaticDemoIntegrationTest {

    @Autowired private MarketSimulation simulation;
    @Autowired private OrderService orders;
    @Autowired private Environment environment;

    @Test
    void tradesAutomaticallyAndReplacesTheRemainingOfferAfterNews() {
        assertEquals("30000", environment.getProperty("market.simulation.event-delay-ms"));
        simulation.submitOrders();

        var initialBuy = orders.findByUser(AutomaticDemo.ACTIVE).stream()
                .filter(order -> order.symbol().equals("PETR4")).findFirst().orElseThrow();
        await().atMost(Duration.ofSeconds(5))
                .until(() -> initialBuy.status() == OrderStatus.PARTIALLY_FILLED);

        simulation.applyEvent(new EconomicEvent("Alta", "Notícia de teste", "PETR4", 5));
        simulation.submitOrders();

        assertEquals(OrderStatus.CANCELLED, initialBuy.status());
        await().atMost(Duration.ofSeconds(5)).until(() -> orders.findByUser(AutomaticDemo.CONSERVATIVE).stream()
                .anyMatch(order -> order.symbol().equals("PETR4") && order.side() == OrderSide.BUY
                        && order.price().compareTo(new BigDecimal("36.75")) == 0
                        && order.status() == OrderStatus.FILLED));
    }
}
