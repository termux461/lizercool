package space.lizercool.vpn;

enum PingEndpoint {
    CLOUDFLARE("Cloudflare 204", "cp.cloudflare.com"),
    GOOGLE("Google 204", "www.google.com");

    final String label;
    final String host;

    PingEndpoint(String label, String host) {
        this.label = label;
        this.host = host;
    }

    String url() { return "https://" + host + "/generate_204"; }

    static PingEndpoint fromId(String id) {
        for (PingEndpoint endpoint : values()) if (endpoint.name().equals(id)) return endpoint;
        return null;
    }
}
