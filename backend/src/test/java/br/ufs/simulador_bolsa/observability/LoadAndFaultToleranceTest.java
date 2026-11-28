package br.ufs.simulador_bolsa.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;

import br.ufs.simulador_bolsa.auth.entity.User;
import br.ufs.simulador_bolsa.auth.repository.UserRepository;
import br.ufs.simulador_bolsa.auth.service.AuthService;
import br.ufs.simulador_bolsa.market.AssetEntity;
import br.ufs.simulador_bolsa.orders.MatchingEngine;
import br.ufs.simulador_bolsa.orders.Order;
import br.ufs.simulador_bolsa.orders.OrderController;
import br.ufs.simulador_bolsa.orders.OrderEntity;
import br.ufs.simulador_bolsa.orders.OrderPersistenceService;
import br.ufs.simulador_bolsa.orders.OrderProcessor;
import br.ufs.simulador_bolsa.orders.OrderRecoveryRunner;
import br.ufs.simulador_bolsa.orders.OrderRepository;
import br.ufs.simulador_bolsa.orders.OrderRequest;
import br.ufs.simulador_bolsa.orders.OrderResult;
import br.ufs.simulador_bolsa.orders.OrderService;
import br.ufs.simulador_bolsa.orders.OrderSide;
import br.ufs.simulador_bolsa.orders.OrderStatus;
import br.ufs.simulador_bolsa.trades.TradeEntity;
import br.ufs.simulador_bolsa.trades.TradeRepository;
import br.ufs.simulador_bolsa.wallet.DatabaseWalletService;
import br.ufs.simulador_bolsa.wallet.PortfolioEntity;
import br.ufs.simulador_bolsa.wallet.PortfolioId;
import br.ufs.simulador_bolsa.wallet.PortfolioRepository;
import br.ufs.simulador_bolsa.wallet.WalletSnapshot;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.websocket.allowed-origins=http://localhost:5173"
)
class LoadAndFaultToleranceTest {

    private static final Logger log = LoggerFactory.getLogger(LoadAndFaultToleranceTest.class);

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PortfolioRepository portfolioRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private TradeRepository tradeRepository;

    @Autowired
    private OrderPersistenceService persistenceService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderProcessor orderProcessor;

    @Autowired
    private MatchingEngine matchingEngine;

    @Autowired
    private DatabaseWalletService walletService;

    @Autowired
    private OrderRecoveryRunner recoveryRunner;

    @Autowired
    private OrderController orderController;

    @Autowired
    private ObservabilityController observabilityController;

    @BeforeEach
    void isolateScenarioState() {
        orderProcessor.awaitIdle();
        matchingEngine.clearBooks();
        orderService.clearInMemoryOrders();
        walletService.clearInMemoryReservations();
        tradeRepository.deleteAllInBatch();
        orderRepository.deleteAllInBatch();
    }

    private void grantShares(String username, String ticker, int quantity, BigDecimal avgPrice) {
        User user = userRepository.findByUsername(username).orElseThrow();
        AssetEntity asset = persistenceService.ensureAsset(ticker);
        PortfolioId id = new PortfolioId(user.getId(), asset.getId());
        PortfolioEntity entity = portfolioRepository.findById(id).orElseGet(() -> {
            PortfolioEntity p = new PortfolioEntity();
            p.setId(id);
            p.setUsuario(user);
            p.setAtivo(asset);
            p.setQuantidade(0);
            p.setPrecoMedio(avgPrice);
            return p;
        });
        entity.setQuantidade(quantity);
        entity.setPrecoMedio(avgPrice);
        portfolioRepository.save(entity);
    }

    private Order awaitProcessed(String orderId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Order order = orderService.findById(orderId).orElse(null);
            if (order != null && order.status() != OrderStatus.RECEIVED
                    && (order.status() == OrderStatus.REJECTED || order.databaseId() != null)) {
                return order;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Timeout aguardando processamento da ordem " + orderId);
    }

    private Order awaitOrderStatus(String orderId, OrderStatus expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Order order = orderService.findById(orderId).orElse(null);
            if (order != null && order.status() == expected) {
                return order;
            }
            Thread.sleep(5);
        }
        Order current = orderService.findById(orderId).orElse(null);
        throw new AssertionError("Timeout aguardando status " + expected + " para ordem " + orderId
                + " (atual=" + (current != null ? current.status() : "null") + ")");
    }

    private void awaitExpectedTradesPersisted(long tradesBefore, int expectedNewTrades) {
        orderProcessor.awaitIdle();
        long currentNewTrades = tradeRepository.count() - tradesBefore;
        assertEquals(expectedNewTrades, currentNewTrades);
    }

    @Test
    void crashRecoveryRestoresOpenOrdersAndExecutesPostRecoveryTrade() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String buyerName = "buyer_fault_" + suffix;
        String sellerName = "seller_fault_" + suffix;

        authService.register(buyerName, "senha123");
        authService.register(sellerName, "senha123");
        grantShares(sellerName, "PETR4", 50, new BigDecimal("30.00"));

        OrderResult buyAck = orderService.submit(new OrderRequest(
                buyerName, "crash-buy-1", "PETR4", OrderSide.BUY, 10L, new BigDecimal("35.00")
        ));
        Order openBuy = awaitProcessed(buyAck.orderId());
        assertEquals(OrderStatus.ACCEPTED, openBuy.status());
        assertNotNull(openBuy.databaseId());

        assertEquals(0, new BigDecimal("9650.00").compareTo(walletService.getAvailableBalance(buyerName)));
        assertEquals(0, new BigDecimal("350.00").compareTo(walletService.getReservedBalance(buyerName)));
        OrderEntity dbOrderBeforeCrash = orderRepository.findById(openBuy.databaseId()).orElseThrow();
        assertEquals("ABERTA", dbOrderBeforeCrash.getStatus());

        Map<String, Object> recoveryReport = recoveryRunner.simulateCrashAndRecover();
        assertEquals("RECOVERED", recoveryReport.get("status"));
        assertEquals(1, ((Number) recoveryReport.get("totalRecoveredOrders")).intValue());

        assertEquals(0, new BigDecimal("9650.00").compareTo(walletService.getAvailableBalance(buyerName)));
        assertEquals(0, new BigDecimal("350.00").compareTo(walletService.getReservedBalance(buyerName)));

        Map<String, Object> bookAfterRecovery = matchingEngine.getBookSnapshot("PETR4");
        assertNotNull(bookAfterRecovery.get("bestBid"));

        OrderResult sellAck = orderService.submit(new OrderRequest(
                sellerName, "post-crash-sell-1", "PETR4", OrderSide.SELL, 10L, new BigDecimal("35.00")
        ));
        Order matchedSell = awaitOrderStatus(sellAck.orderId(), OrderStatus.FILLED);
        assertEquals(OrderStatus.FILLED, matchedSell.status());

        WalletSnapshot buyerSnap = walletService.getSnapshot(buyerName);
        assertEquals(0, new BigDecimal("9650.00").compareTo(buyerSnap.balance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(buyerSnap.reservedBalance()));
        assertTrue(buyerSnap.positions().stream()
                .anyMatch(p -> "PETR4".equals(p.symbol()) && p.quantity() == 10L));

        OrderEntity dbOrderAfterTrade = orderRepository.findById(openBuy.databaseId()).orElseThrow();
        assertEquals("EXECUTADA", dbOrderAfterTrade.getStatus());
    }

    @Test
    void recoveryKeepsPartialBuyProgressAndCompletedSellInHistory() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String buyerName = "buyer_partial_" + suffix;
        String sellerName = "seller_partial_" + suffix;
        BigDecimal price = new BigDecimal("35.00");

        authService.register(buyerName, "senha123");
        authService.register(sellerName, "senha123");
        grantShares(sellerName, "PETR4", 5, price);

        String buyClientId = "partial-buy-" + suffix;
        OrderResult buyAck = orderService.submit(new OrderRequest(
                buyerName, buyClientId, "PETR4", OrderSide.BUY, 3L, price));
        Order buyBeforeCrash = awaitProcessed(buyAck.orderId());

        OrderResult sellAck = orderService.submit(new OrderRequest(
                sellerName, "partial-sell-" + suffix, "PETR4", OrderSide.SELL, 1L, price));
        Order sellBeforeCrash = awaitOrderStatus(sellAck.orderId(), OrderStatus.FILLED);
        orderProcessor.awaitIdle();
        assertEquals(OrderStatus.PARTIALLY_FILLED,
                orderService.findById(buyBeforeCrash.orderId()).orElseThrow().status());

        OrderEntity dbBuy = orderRepository.findById(buyBeforeCrash.databaseId()).orElseThrow();
        OrderEntity dbSell = orderRepository.findById(sellBeforeCrash.databaseId()).orElseThrow();
        assertEquals(2, dbBuy.getQuantidade());
        assertEquals(1, dbBuy.getQuantidadeExecutada());
        assertEquals("ABERTA", dbBuy.getStatus());
        assertEquals(0, dbSell.getQuantidade());
        assertEquals(1, dbSell.getQuantidadeExecutada());
        assertEquals("EXECUTADA", dbSell.getStatus());

        Map<String, Object> report = recoveryRunner.simulateCrashAndRecover();
        assertEquals("RECOVERED", report.get("status"));
        assertEquals(1, ((Number) report.get("totalRecoveredOrders")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> details = (List<Map<String, Object>>) report.get("recoveredOrders");
        assertEquals(1, details.size());
        assertEquals(3L, ((Number) details.getFirst().get("quantity")).longValue());
        assertEquals(1L, ((Number) details.getFirst().get("executedQuantity")).longValue());
        assertEquals(2L, ((Number) details.getFirst().get("remainingQuantity")).longValue());
        assertEquals("PARTIALLY_FILLED", details.getFirst().get("status"));

        Order buyAfter = orderService.findById(buyBeforeCrash.orderId()).orElseThrow();
        assertEquals(buyBeforeCrash.orderId(), buyAfter.orderId());
        assertEquals(buyClientId, buyAfter.clientOrderId());
        assertEquals(OrderStatus.PARTIALLY_FILLED, buyAfter.status());
        assertEquals(3L, buyAfter.quantity());
        assertEquals(1L, buyAfter.filledQuantity());
        assertEquals(2L, buyAfter.remainingQuantity());

        assertEquals(0, new BigDecimal("70.00").compareTo(walletService.getReservedBalance(buyerName)));
        assertEquals(0, new BigDecimal("9895.00").compareTo(walletService.getAvailableBalance(buyerName)));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bids = (List<Map<String, Object>>) matchingEngine.getBookSnapshot("PETR4").get("bids");
        assertEquals(2L, ((Number) bids.getFirst().get("quantity")).longValue());

        Order sellAfter = orderService.findById(sellBeforeCrash.orderId()).orElseThrow();
        assertEquals(OrderStatus.FILLED, sellAfter.status());
        assertEquals(1L, sellAfter.quantity());
        assertEquals(1L, sellAfter.filledQuantity());
        assertTrue(orderService.findByUser(sellerName).stream()
                .anyMatch(o -> sellBeforeCrash.orderId().equals(o.orderId()) && o.status() == OrderStatus.FILLED));
        assertHistory(buyerName, buyAck.orderId(), buyClientId, OrderStatus.PARTIALLY_FILLED, 3L, 1L, 2L);
        assertHistory(sellerName, sellAck.orderId(), sellAck.clientOrderId(), OrderStatus.FILLED, 1L, 1L, 0L);
        assertEquals(0L, walletService.getReservedShares(sellerName, "PETR4"));
        assertEquals(List.of(), matchingEngine.getBookSnapshot("PETR4").get("asks"));

        OrderResult duplicate = orderService.submit(new OrderRequest(
                buyerName, buyClientId, "PETR4", OrderSide.BUY, 3L, price));
        assertEquals(buyBeforeCrash.orderId(), duplicate.orderId());
        orderProcessor.awaitIdle();
        assertEquals(1, orderRepository.findAll().stream()
                .filter(o -> buyClientId.equals(o.getClientOrderId())).count());
        assertEquals(bids, matchingEngine.getBookSnapshot("PETR4").get("bids"));
        assertEquals(0, new BigDecimal("70.00").compareTo(walletService.getReservedBalance(buyerName)));
        assertEquals(1, tradeRepository.count());

        OrderEntity dbBuyAfterRecovery = orderRepository.findById(buyBeforeCrash.databaseId()).orElseThrow();
        assertEquals(2, dbBuyAfterRecovery.getQuantidade());
        assertEquals(1, dbBuyAfterRecovery.getQuantidadeExecutada());
    }

    @Test
    void recoveryUsesTradeQuantityForMigratedCompletedOrder() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String buyerName = "buyer_legacy_" + suffix;
        String sellerName = "seller_legacy_" + suffix;
        BigDecimal price = new BigDecimal("35.00");
        authService.register(buyerName, "senha123");
        authService.register(sellerName, "senha123");
        User buyer = userRepository.findByUsername(buyerName).orElseThrow();
        User seller = userRepository.findByUsername(sellerName).orElseThrow();
        AssetEntity asset = persistenceService.ensureAsset("PETR4");

        // O schema.sql preenche a execução pelo histórico e preserva a quantidade legada.
        OrderEntity buy = orderRepository.save(OrderEntity.builder()
                .usuario(buyer).ativo(asset).tipo("COMPRA").status("ABERTA")
                .quantidade(2).quantidadeExecutada(1).precoAlvo(price).build());
        OrderEntity sell = orderRepository.save(OrderEntity.builder()
                .usuario(seller).ativo(asset).tipo("VENDA").status("EXECUTADA")
                .quantidade(1).quantidadeExecutada(1).precoAlvo(price).build());
        tradeRepository.save(TradeEntity.builder()
                .ordemCompra(buy).ordemVenda(sell).ativo(asset)
                .quantidadeExecutada(1).precoExecutado(price).build());

        recoveryRunner.simulateCrashAndRecover();

        assertHistory(buyerName, buy.getOrderId(), buy.getClientOrderId(), OrderStatus.PARTIALLY_FILLED, 3L, 1L, 2L);
        assertHistory(sellerName, sell.getOrderId(), sell.getClientOrderId(), OrderStatus.FILLED, 1L, 1L, 0L);
        assertEquals(1, orderRepository.findById(sell.getId()).orElseThrow().getQuantidade());
        assertEquals(1, tradeRepository.count());
    }

    private void assertHistory(String username, String orderId, String clientOrderId, OrderStatus status,
                               long quantity, long filledQuantity, long remainingQuantity) {
        SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        headers.setUser(() -> username);

        JsonNode response = JsonMapper.builder().build().valueToTree(orderController.myOrders(headers));
        assertEquals("ORDER_HISTORY", response.required("type").asString());
        JsonNode orders = response.required("data");
        assertEquals(1, orders.size());
        JsonNode order = orders.required(0);
        assertEquals(orderId, order.required("orderId").asString());
        assertEquals(clientOrderId, order.required("clientOrderId").asString());
        assertEquals(status.name(), order.required("status").asString());
        assertEquals(quantity, order.required("quantity").asLong());
        assertEquals(filledQuantity, order.required("filledQuantity").asLong());
        assertEquals(remainingQuantity, order.required("remainingQuantity").asLong());
    }

    @Test
    void loadScenarios5_20_50_100ConcurrentUsers() throws Exception {
        int[] scenarios = {5, 20, 50, 100};

        for (int usersCount : scenarios) {
            ScenarioMetric m = runLoadScenario(usersCount);
            assertEquals(m.users, m.processedOrders);
            assertEquals(usersCount / 2, m.tradesExecuted);
            assertTrue(m.throughputOrdersPerSec > 0);
        }

        Map<String, Object> metrics = observabilityController.metrics().getBody();
        assertNotNull(metrics);
        assertTrue(metrics.containsKey("orders"));
        assertTrue(metrics.containsKey("trades"));
        assertTrue(metrics.containsKey("resources"));
    }

    private ScenarioMetric runLoadScenario(int concurrentUsers) throws Exception {
        String runTag = "load" + concurrentUsers + "_" + UUID.randomUUID().toString().substring(0, 6);
        List<String> usernames = new ArrayList<>(concurrentUsers);
        String symbol = "VALE3";

        matchingEngine.clearBooks();
        long tradesBefore = tradeRepository.count();

        for (int i = 0; i < concurrentUsers; i++) {
            String u = runTag + "_u" + i;
            authService.register(u, "pass123");
            if (i % 2 == 0) {
                grantShares(u, symbol, 100, new BigDecimal("65.00"));
            }
            usernames.add(u);
        }

        ExecutorService pool = Executors.newFixedThreadPool(concurrentUsers);
        CountDownLatch ready = new CountDownLatch(concurrentUsers);
        CountDownLatch startGun = new CountDownLatch(1);
        List<Future<Double>> futures = new ArrayList<>(concurrentUsers);

        long batchStartNanos;
        try {
            for (int i = 0; i < concurrentUsers; i++) {
                final int idx = i;
                final String user = usernames.get(idx);
                final OrderSide side = (idx % 2 == 0) ? OrderSide.SELL : OrderSide.BUY;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    startGun.await();
                    long t0 = System.nanoTime();
                    OrderResult ack = orderService.submit(new OrderRequest(
                            user,
                            "cid-" + runTag + "-" + idx,
                            symbol,
                            side,
                            5L,
                            new BigDecimal("68.00")
                    ));
                    Order finalOrder = awaitProcessed(ack.orderId());
                    assertFalse(finalOrder.status() == OrderStatus.REJECTED);
                    return (System.nanoTime() - t0) / 1_000_000.0;
                }));
            }

            ready.await(10, TimeUnit.SECONDS);
            batchStartNanos = System.nanoTime();
            startGun.countDown();

            List<Double> latencies = new ArrayList<>(concurrentUsers);
            for (Future<Double> f : futures) {
                latencies.add(f.get(30, TimeUnit.SECONDS));
            }
            awaitExpectedTradesPersisted(tradesBefore, concurrentUsers / 2);

            long totalElapsedNanos = System.nanoTime() - batchStartNanos;
            double totalElapsedSec = Math.max(0.001, totalElapsedNanos / 1_000_000_000.0);

            int persistedTrades = Math.toIntExact(tradeRepository.count() - tradesBefore);

            Collections.sort(latencies);
            double min = latencies.getFirst();
            double max = latencies.getLast();
            double avg = latencies.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            int p95Idx = Math.min(latencies.size() - 1, (int) Math.ceil(latencies.size() * 0.95) - 1);
            double p95 = latencies.get(Math.max(0, p95Idx));
            double throughput = concurrentUsers / totalElapsedSec;

            Runtime rt = Runtime.getRuntime();
            double heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0);

            log.info("LOAD_SCENARIO_COMPLETED users={} orders={} trades={} minMs={} avgMs={} maxMs={} p95Ms={} throughputOrdSec={} heapMb={}",
                    concurrentUsers, concurrentUsers, persistedTrades,
                    fmt(min), fmt(avg), fmt(max), fmt(p95), fmt(throughput), fmt(heapMb));

            return new ScenarioMetric(concurrentUsers, concurrentUsers, persistedTrades, min, avg, max, p95, throughput, heapMb);
        } finally {
            pool.shutdownNow();
        }
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private record ScenarioMetric(
            int users,
            int processedOrders,
            int tradesExecuted,
            double minMs,
            double avgMs,
            double maxMs,
            double p95Ms,
            double throughputOrdersPerSec,
            double heapUsedMb
    ) {
    }
}
