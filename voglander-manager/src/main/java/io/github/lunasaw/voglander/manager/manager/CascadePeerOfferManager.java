package io.github.lunasaw.voglander.manager.manager;

import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;
import io.github.lunasaw.voglander.repository.cascade.CascadePeerOfferStore;

/** 同一登记只能重放原代次，不能替换对端事实或创建本地资源。 */
public final class CascadePeerOfferManager {
    private final CascadePeerOfferStore store;

    @Autowired
    public CascadePeerOfferManager(DataSource source) {
        this(new CascadePeerOfferStore(source));
    }

    public CascadePeerOfferManager(CascadePeerOfferStore store) {
        this.store = store;
    }

    public record Peer(String localSite, String peerSite, String role) {
        public static Peer forLocalRole(String localSite, String peerSite, String localRole) {
            Leg opposite = Leg.valueOf(localRole) == Leg.UPPER ? Leg.LOWER : Leg.UPPER;
            return new Peer(localSite, peerSite, opposite.name());
        }
    }

    /** 保留原单语句提交边界。唯一键冲突后在可读连接上核对，其他存储故障直接上抛。 */
    public boolean register(Peer peer, UUID attempt, UUID owner) {
        try {
            store.insert(attempt, peer.localSite(), peer.peerSite(), peer.role(), owner);
            return true;
        } catch (DataAccessException failure) {
            if (!CascadePeerOfferStore.isDuplicateInsert(failure)) throw failure;
            var stored = store.owner(attempt, peer.localSite(), peer.peerSite(), peer.role());
            return stored.orElseThrow(() -> failure).equals(owner);
        }
    }

    public boolean registered(Peer peer, UUID attempt) {
        return store.owner(attempt, peer.localSite(), peer.peerSite(), peer.role()).isPresent();
    }
}
