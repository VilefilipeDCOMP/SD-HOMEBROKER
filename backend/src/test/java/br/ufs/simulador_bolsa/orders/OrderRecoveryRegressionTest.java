package br.ufs.simulador_bolsa.orders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import br.ufs.simulador_bolsa.auth.entity.User;
import br.ufs.simulador_bolsa.market.AssetEntity;
import br.ufs.simulador_bolsa.observability.MarketMetricsService;
import br.ufs.simulador_bolsa.wallet.DatabaseWalletService;

/** Regressão da recuperação: total executado/restante, identidade persistida e histórico. */
class OrderRecoveryRegressionTest {

    private static User user(long id, String username) {
        return User.builder().id(id).username(username)
                .saldo(new BigDecimal("10000.00")).build();
    }

    private static AssetEntity asset() {
        return AssetEntity.builder().id(3L).ticker("ITUB4")
                .nomeEmpresa("Itaú").precoAtual(new BigDecimal("35.00")).build();
    }

    private static OrderEntity partialOrder() {
        return OrderEntity.builder()
                .id(42L)
                .usuario(user(7L, "ana"))
                .ativo(asset())
                .tipo("COMPRA")
                .quantidade(2)
                .quantidadeExecutada(1)
                .precoAlvo(new BigDecimal("35.00"))
                .status("ABERTA")
                .clientOrderId("cid-original")
                .orderId("order-uuid-original")
                .build();
    }

    private static OrderEntity completedSell() {
        return OrderEntity.builder()
                .id(43L)
                .usuario(user(8L, "vendedor"))
                .ativo(asset())
                .tipo("VENDA")
                .quantidade(0)
                .quantidadeExecutada(3)
                .precoAlvo(new BigDecimal("35.00"))
                .status("EXECUTADA")
                .clientOrderId("cid-sell")
                .orderId("order-sell")
                .build();
    }

    private static OrderRecoveryRunner runner(OrderRepository repo, OrderService orderService,
                                              MatchingEngine engine, DatabaseWalletService wallet) {
        return new OrderRecoveryRunner(
                repo, mock(OrderPersistenceService.class), orderService, engine, wallet,
                mock(MarketMetricsService.class));
    }

    @Test
    void recoveryKeepsTotalExecutedAndRemainingForPartialOrder() {
        OrderRepository repo = mock(OrderRepository.class);
        OrderService orderService = new OrderService(mock(OrderValidator.class), mock(OrderProcessor.class));
        MatchingEngine engine = mock(MatchingEngine.class);
        DatabaseWalletService wallet = mock(DatabaseWalletService.class);

        when(repo.findAllWithAssetAndUser()).thenReturn(List.of(partialOrder()));
        when(wallet.reserveFunds(anyString(), any())).thenReturn(true);

        List<Map<String, Object>> recovered = runner(repo, orderService, engine, wallet).recoverOpenOrders();

        assertEquals(1, recovered.size());
        Map<String, Object> item = recovered.getFirst();
        assertEquals("order-uuid-original", item.get("orderId"));
        assertEquals("cid-original", item.get("clientOrderId"));
        assertEquals(3L, item.get("quantity"));
        assertEquals(1L, item.get("executedQuantity"));
        assertEquals(2L, item.get("remainingQuantity"));
        assertEquals("PARTIALLY_FILLED", item.get("status"));

        ArgumentCaptor<Order> restored = ArgumentCaptor.forClass(Order.class);
        verify(engine).restoreOrder(restored.capture());
        Order order = restored.getValue();
        assertEquals("order-uuid-original", order.orderId());
        assertEquals("cid-original", order.clientOrderId());
        assertEquals(3L, order.quantity());
        assertEquals(1L, order.filledQuantity());
        assertEquals(2L, order.remainingQuantity());
        assertEquals(42L, order.databaseId());
        assertEquals(OrderStatus.PARTIALLY_FILLED, order.status());

        verify(wallet).reserveFunds("ana", new BigDecimal("70.00"));
        assertEquals(1, orderService.findByUser("ana").size());
    }

    @Test
    void recoveryUsesSyntheticIdsForLegacyRows() {
        OrderRepository repo = mock(OrderRepository.class);
        OrderService orderService = new OrderService(mock(OrderValidator.class), mock(OrderProcessor.class));
        DatabaseWalletService wallet = mock(DatabaseWalletService.class);

        OrderEntity legacy = partialOrder();
        legacy.setOrderId(null);
        legacy.setClientOrderId(null);
        when(repo.findAllWithAssetAndUser()).thenReturn(List.of(legacy));
        when(wallet.reserveFunds(anyString(), any())).thenReturn(true);

        List<Map<String, Object>> recovered = runner(repo, orderService, mock(MatchingEngine.class), wallet)
                .recoverOpenOrders();

        assertEquals("db-42", recovered.getFirst().get("orderId"));
        assertEquals("recovered-42", recovered.getFirst().get("clientOrderId"));
    }

    @Test
    void partialBuyAndCompletedSellAreBothAvailableAfterRecovery() {
        OrderRepository repo = mock(OrderRepository.class);
        OrderService orderService = new OrderService(mock(OrderValidator.class), mock(OrderProcessor.class));
        MatchingEngine engine = mock(MatchingEngine.class);
        DatabaseWalletService wallet = mock(DatabaseWalletService.class);

        when(repo.findAllWithAssetAndUser()).thenReturn(List.of(partialOrder(), completedSell()));
        when(wallet.reserveFunds(anyString(), any())).thenReturn(true);

        List<Map<String, Object>> recovered = runner(repo, orderService, engine, wallet).recoverOpenOrders();

        assertEquals(1, recovered.size());

        Order buy = orderService.findById("order-uuid-original").orElseThrow();
        assertEquals(OrderStatus.PARTIALLY_FILLED, buy.status());
        assertEquals(3L, buy.quantity());
        assertEquals(1L, buy.filledQuantity());
        assertEquals(2L, buy.remainingQuantity());

        Order sell = orderService.findById("order-sell").orElseThrow();
        assertEquals(OrderStatus.FILLED, sell.status());
        assertEquals(3L, sell.quantity());
        assertEquals(3L, sell.filledQuantity());
        assertEquals(43L, sell.databaseId());
        assertEquals(1, orderService.findByUser("vendedor").size());

        verify(engine).restoreOrder(buy);
        verify(engine, never()).restoreOrder(sell);
        verify(wallet).reserveFunds("ana", new BigDecimal("70.00"));
        verify(wallet, never()).reserveShares(eq("vendedor"), anyString(), anyLong());
    }
}
