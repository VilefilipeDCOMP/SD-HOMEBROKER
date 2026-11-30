package br.ufs.simulador_bolsa.simulation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import br.ufs.simulador_bolsa.communication.MarketEventPublisher;
import br.ufs.simulador_bolsa.market.Asset;
import br.ufs.simulador_bolsa.market.AssetCatalog;
import br.ufs.simulador_bolsa.market.AssetEntity;
import br.ufs.simulador_bolsa.market.AssetRepository;
import br.ufs.simulador_bolsa.orders.Order;
import br.ufs.simulador_bolsa.orders.OrderRequest;
import br.ufs.simulador_bolsa.orders.OrderResult;
import br.ufs.simulador_bolsa.orders.OrderService;
import br.ufs.simulador_bolsa.orders.OrderSide;
import br.ufs.simulador_bolsa.orders.OrderStatus;
import br.ufs.simulador_bolsa.wallet.WalletPort;

@Slf4j
@RequiredArgsConstructor
@Configuration(proxyBeanMethods = false)
@Profile("simulation")
@EnableScheduling
class MarketSimulation {

    private static final Map<String, Long> QUANTITIES = Map.of("npc_conservador", 1L, "npc_ativo", 5L);

    private final NpcAccounts accounts;
    private final AssetCatalog catalog;
    private final AssetRepository assets;
    private final WalletPort wallet;
    private final OrderService orders;
    private final MarketEventPublisher publisher;
    @Autowired(required = false)
    private AutomaticDemo automaticDemo;
    private volatile EconomicEvent currentEvent;

    @Scheduled(initialDelayString = "${market.simulation.event-delay-ms:600000}",
            fixedDelayString = "${market.simulation.event-delay-ms:600000}")
    void generateEvent() {
        List<Asset> availableAssets = catalog.listAll();
        if (availableAssets.isEmpty()) {
            return;
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String symbol = availableAssets.get(random.nextInt(availableAssets.size())).symbol();
        EconomicEvent event = random.nextBoolean()
                ? new EconomicEvent("Perspectiva de alta", "A demanda por " + symbol + " aumentou.", symbol, 5)
                : new EconomicEvent("Perspectiva de queda", "A demanda por " + symbol + " caiu.", symbol, -5);
        applyEvent(event);
    }

    void applyEvent(EconomicEvent event) {
        currentEvent = event;
        log.info("ECONOMIC_EVENT_APPLIED symbol={} impactPercent={}", event.symbol(), event.impactPercent());
        try {
            publisher.publish("ECONOMIC_EVENT", event);
        } catch (RuntimeException e) {
            log.warn("ECONOMIC_EVENT_NOTIFY_FAILED symbol={}", event.symbol(), e);
        }
    }

    @Scheduled(initialDelayString = "${market.simulation.order-delay-ms:5000}",
            fixedDelayString = "${market.simulation.order-delay-ms:5000}")
    void submitOrders() {
        EconomicEvent event = currentEvent;
        List<Asset> availableAssets = catalog.listAll();
        if (automaticDemo != null) {
            if (automaticDemo.isReady()) {
                try {
                    submitDemoOrders(availableAssets, event);
                } catch (RuntimeException e) {
                    log.warn("NPC_DEMO_CYCLE_FAILED", e);
                }
            }
            return;
        }
        QUANTITIES.forEach((username, quantity) -> {
            try {
                String userId = accounts.ensureAccount(username);
                Set<String> symbolsWithOpenOrders = orders.findByUser(userId).stream()
                        .filter(order -> isOpen(order.status()))
                        .map(Order::symbol)
                        .collect(Collectors.toSet());
                for (Asset asset : availableAssets) {
                    if (!symbolsWithOpenOrders.contains(asset.symbol())) {
                        submitOrder(userId, quantity, asset, event);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("NPC_CYCLE_FAILED username={}", username, e);
            }
        });
    }

    private void submitDemoOrders(List<Asset> availableAssets, EconomicEvent event) {
        automaticDemo.ensureAccounts(availableAssets);
        String conservative = AutomaticDemo.CONSERVATIVE;
        String active = AutomaticDemo.ACTIVE;
        Map<String, List<Order>> openOrders = Map.of(
                conservative, orders.findByUser(conservative).stream().filter(this::isOpen).toList(),
                active, orders.findByUser(active).stream().filter(this::isOpen).toList());
        for (Asset asset : availableAssets) {
            String symbol = asset.symbol();
            AutomaticDemo.Quote quote = automaticDemo.quoteFor(asset, event);
            // Libera as reservas dos dois lados antes de enviar ordens com os novos limites.
            List<Order> outdated = openOrders.values().stream().flatMap(List::stream)
                    .filter(order -> order.symbol().equals(symbol))
                    .filter(order -> order.side() != quote.sideFor(order.userId())
                            || order.price().compareTo(quote.price()) != 0)
                    .filter(this::isOpen).toList();
            outdated.forEach(order -> orders.cancelOrder(order.orderId(), order.userId()));
            if (outdated.stream().anyMatch(this::isOpen)) {
                continue;
            }

            submitDemoOrder(conservative, QUANTITIES.get("npc_conservador"), symbol, quote, openOrders);
            submitDemoOrder(active, QUANTITIES.get("npc_ativo"), symbol, quote, openOrders);
        }
    }

    private void submitDemoOrder(String username, long quantity, String symbol, AutomaticDemo.Quote quote,
            Map<String, List<Order>> openOrders) {
        if (openOrders.get(username).stream().anyMatch(order -> order.symbol().equals(symbol) && isOpen(order.status()))) {
            return;
        }
        OrderSide side = quote.sideFor(username);
        submitOrder(username, quantity, symbol, side, quote.price());
    }

    private void submitOrder(String userId, long quantity, Asset asset, EconomicEvent event) {
        String symbol = asset.symbol();
        long availableShares = wallet.getAvailableShares(userId, symbol);
        int impact = event != null && symbol.equals(event.symbol()) ? event.impactPercent() : 0;
        OrderSide side = impact < 0 || (impact == 0 && availableShares > 0) ? OrderSide.SELL : OrderSide.BUY;
        // A notícia altera o limite do NPC. A cotação oficial vem da negociação.
        BigDecimal marketPrice = assets.findByTicker(symbol).map(AssetEntity::getPrecoAtual).orElse(asset.currentPrice());
        submitOrder(userId, quantity, symbol, side, adjustedPrice(marketPrice, impact), availableShares);
    }

    static BigDecimal adjustedPrice(BigDecimal marketPrice, int impact) {
        return marketPrice.multiply(BigDecimal.valueOf(100L + impact, 2)).setScale(2, RoundingMode.HALF_UP);
    }

    private void submitOrder(String userId, long quantity, String symbol, OrderSide side, BigDecimal price) {
        long availableShares = side == OrderSide.SELL ? wallet.getAvailableShares(userId, symbol) : 0;
        submitOrder(userId, quantity, symbol, side, price, availableShares);
    }

    private void submitOrder(String userId, long quantity, String symbol, OrderSide side, BigDecimal price,
            long availableShares) {
        if (side == OrderSide.SELL) {
            quantity = Math.min(quantity, availableShares);
            if (quantity == 0) {
                return;
            }
        }

        if (side == OrderSide.BUY && wallet.getAvailableBalance(userId).compareTo(price.multiply(BigDecimal.valueOf(quantity))) < 0) {
            return;
        }

        OrderRequest request = new OrderRequest(userId, UUID.randomUUID().toString(), symbol, side, quantity, price);
        OrderResult result = orders.submit(request);
        log.info("NPC_ORDER_SUBMITTED userId={} clientOrderId={} orderId={} symbol={} side={} quantity={} price={} status={} reason={}",
                userId, request.clientOrderId(), result.orderId(), symbol, side, quantity, price, result.status(), result.reason());
    }

    private boolean isOpen(OrderStatus status) {
        return status == OrderStatus.RECEIVED || status == OrderStatus.ACCEPTED || status == OrderStatus.PARTIALLY_FILLED;
    }

    private boolean isOpen(Order order) {
        return isOpen(order.status());
    }
}
