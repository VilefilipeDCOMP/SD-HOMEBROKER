package br.ufs.simulador_bolsa.simulation;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import br.ufs.simulador_bolsa.market.Asset;
import br.ufs.simulador_bolsa.market.AssetRepository;
import br.ufs.simulador_bolsa.orders.OrderSide;
import br.ufs.simulador_bolsa.wallet.PortfolioEntity;
import br.ufs.simulador_bolsa.wallet.PortfolioId;
import br.ufs.simulador_bolsa.wallet.PortfolioRepository;
import lombok.RequiredArgsConstructor;

@Component
@Profile("demo-auto")
@RequiredArgsConstructor
class AutomaticDemo {

    static final String CONSERVATIVE = "npc_demo_conservador";
    static final String ACTIVE = "npc_demo_ativo";
    private static final int INITIAL_SHARES = 100;

    private final NpcAccounts accounts;
    private final AssetRepository assets;
    private final PortfolioRepository portfolios;
    private final Map<String, Quote> quotes = new HashMap<>();
    private volatile boolean ready;

    @EventListener
    void onReadiness(AvailabilityChangeEvent<ReadinessState> event) {
        ready = event.getState() == ReadinessState.ACCEPTING_TRAFFIC;
    }

    boolean isReady() {
        return ready;
    }

    void ensureAccounts(List<Asset> catalog) {
        for (String username : List.of(CONSERVATIVE, ACTIVE)) {
            accounts.ensureAccount(username, user -> {
                for (Asset asset : catalog) {
                    var entity = assets.findByTicker(asset.symbol()).orElseThrow();
                    portfolios.save(PortfolioEntity.builder()
                            .id(new PortfolioId(user.getId(), entity.getId()))
                            .usuario(user)
                            .ativo(entity)
                            .quantidade(INITIAL_SHARES)
                            .precoMedio(asset.currentPrice())
                            .build());
                }
            });
        }
    }

    Quote quoteFor(Asset asset, EconomicEvent news) {
        Quote previous = quotes.computeIfAbsent(asset.symbol(),
                symbol -> new Quote(asset.currentPrice(), ACTIVE, CONSERVATIVE, null));
        if (news == null || !asset.symbol().equals(news.symbol()) || previous.news() == news) {
            return previous;
        }

        // Fixar um preço por notícia evita reaplicar o percentual a cada negociação.
        Quote updated = new Quote(MarketSimulation.adjustedPrice(asset.currentPrice(), news.impactPercent()),
                previous.seller(), previous.buyer(), news);
        quotes.put(asset.symbol(), updated);
        return updated;
    }

    record Quote(BigDecimal price, String buyer, String seller, EconomicEvent news) {
        OrderSide sideFor(String username) {
            return username.equals(buyer) ? OrderSide.BUY : OrderSide.SELL;
        }
    }
}
