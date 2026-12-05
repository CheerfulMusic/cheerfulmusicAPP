package com.qingfeng.music.server.payment;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "QF_SINGER_LIMITED=true", "server.address=127.0.0.1","qingfeng.invite-gate.enabled=false",
    "spring.datasource.url=jdbc:h2:mem:limited_purchase;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "qingfeng.payments.enabled=true","qingfeng.paypal.enabled=true","qingfeng.stripe.enabled=true",
    "qingfeng.paypal.environment=sandbox","qingfeng.paypal.client-id=fixture","qingfeng.paypal.client-secret=fixture",
    "qingfeng.stripe.environment=sandbox","qingfeng.stripe.account-id=acct_limitedtest",
    "qingfeng.stripe.api-key=sk_test_localfixture","qingfeng.stripe.webhook-secret=whsec_localfixture"
})
@ActiveProfiles("test")
@DirtiesContext
class LimitedNewPurchaseHttpTest {
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate db;
    @Autowired Environment env;
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient client=HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    private String csrf;

    private HttpResponse<String> request(String path,String body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if (body!=null) builder.header("Content-Type","application/json").header("X-XSRF-TOKEN",csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void localAuthenticatedBuyerCanReadHistoryButCoreWalletsCannotCreateAnOrder() throws Exception {
        assertEquals("true",env.getProperty("qingfeng.singer.limited"));
        csrf=json.readTree(request("/api/public/csrf",null).body()).path("token").asText();
        var session=request("/api/public/session","{}");
        assertEquals(200,session.statusCode());
        String owner=json.readTree(session.body()).path("creatorId").asText();
        assertFalse(owner.isBlank());
        db.update("INSERT INTO creator_google_identity(subject_hash,creator_id,created_at,updated_at) VALUES (?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "a".repeat(64),owner);
        for (String wallet:List.of("payments","paypal","stripe")) {
            assertEquals("false",env.getProperty("qingfeng."+wallet+".accepting-new-orders"));
            String path="/api/app/"+wallet+"/orders";
            var result=request(path,"{\"packageId\":\"starter-USD\",\"paymentMethod\":\"card\"}");
            assertEquals(503,result.statusCode(),path+" "+result.body());
            var history=request(path,null);
            assertEquals(200,history.statusCode(),path+" "+history.body());
        }
        assertEquals(503,request("/api/app/wechat/quote","{\"kind\":\"TOPUP\",\"packageId\":\"starter-USD\"}").statusCode());
        assertEquals("false",env.getProperty("qingfeng.wechat.h5.accepting-new-orders"));
        assertEquals(503,request("/api/app/wechat/checkout","{\"quoteId\":\"b192021c-a6c6-4617-a240-08833d01a913\",\"mobileH5\":true}").statusCode());
        assertEquals(503,request("/api/app/stripe/membership/payment-page","{}").statusCode());
        assertEquals(503,request("/api/app/stripe/membership/checkout","{\"plan\":\"basic\"}").statusCode());
        assertEquals(503,request("/api/app/paypal/membership/checkout","{\"plan\":\"basic\"}").statusCode());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM payment_order",Integer.class));
    }
}
