package com.omnilabel.backend;

import com.omnilabel.backend.config.LocalOnlyFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LocalOnlyFilterTest {

    @Test
    void onlyOurOwnPageReachesTheApi() throws Exception {
        assertEquals(200, call("127.0.0.1", "same-origin", "/api/labels"));
        assertEquals(200, call("localhost", "same-origin", "/api/labels"));
        assertEquals(200, call("127.0.0.1", null, "/api/labels"), "older browsers do not send the header");
        assertEquals(200, call("127.0.0.1", "none", "/api/labels"), "address typed by the user");

        assertEquals(403, call("127.0.0.1", "cross-site", "/api/labels/1/sync-stream"));
        assertEquals(403, call("evil.example", "same-origin", "/api/labels"));
        assertEquals(200, call("127.0.0.1", "cross-site", "/"), "links to the page itself are fine");
    }

    private static int call(String host, String site, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setServerName(host);
        if (site != null) request.addHeader("Sec-Fetch-Site", site);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new LocalOnlyFilter().doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }
}
