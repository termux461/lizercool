package space.lizercool.vpn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

record ServerFavorites(Set<String> fingerprints, boolean autoOnly) {
    ServerFavorites {
        fingerprints = Collections.unmodifiableSet(new HashSet<>(fingerprints));
    }

    boolean contains(Xray.Server server) {
        return fingerprints.contains(server.fingerprint());
    }

    ServerFavorites toggled(Xray.Server server) {
        var next = new HashSet<>(fingerprints);
        if (!next.remove(server.fingerprint())) next.add(server.fingerprint());
        return new ServerFavorites(next, autoOnly);
    }

    List<Xray.Server> displayOrder(List<Xray.Server> servers) {
        if (fingerprints.isEmpty()) return servers;
        var ordered = new ArrayList<Xray.Server>(servers.size());
        for (Xray.Server server : servers) if (contains(server)) ordered.add(server);
        for (Xray.Server server : servers) if (!contains(server)) ordered.add(server);
        return ordered;
    }

    List<Xray.Server> autoCandidates(List<Xray.Server> servers) {
        if (!autoOnly) return servers;
        var candidates = new ArrayList<Xray.Server>();
        for (Xray.Server server : servers) if (contains(server)) candidates.add(server);
        return candidates;
    }
}
