package com.qingfeng.music.server.payment;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class StripeCheckoutRequestsTest {
    private final ObjectMapper json=new ObjectMapper();
    private JdbcTemplate database(boolean migrated) {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        if(migrated)new ResourceDatabasePopulator(new ClassPathResource("db/migration/V81__stripe_checkout_requests.sql")).execute(source);
        return new JdbcTemplate(source);
    }

    @Test void aLostResponseRetriesTheExactSavedBodyWithoutReadingPriceMetadataOrNewReturnUrls() {
        var db=database(true);var sent=new ArrayList<Map<String,String>>();
        var gateway=new StripeCheckoutGateway(json,(method,path,fields)->{
            if("/account".equals(path))return json.createObjectNode().put("id","acct_offline12345678").put("country","GB");
            assertEquals("/checkout/sessions",path);sent.add(Map.copyOf(fields));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM stripe_checkout_request",Integer.class));
            if(sent.size()==1)throw new StripeCheckoutGateway.StripeRemoteException(0);
            return json.createObjectNode().put("id","cs_original");
        },"acct_offline12345678","whsec_fixture");
        var store=new StripeCheckoutRequests(db,gateway);
        var fields=gateway.membershipRequest("original","price_original",1234,"apple_pay");
        store.save(StripeCheckoutRequests.MEMBERSHIP,"original",fields);
        assertThrows(StripeCheckoutGateway.StripeRemoteException.class,()->gateway.frozenCheckout(StripeCheckoutRequests.MEMBERSHIP,"original",store.find(StripeCheckoutRequests.MEMBERSHIP,"original")));
        ReflectionTestUtils.setField(gateway,"successUrl","https://cheerfulmusic.com/recharge?new=1&checkout_session_id={CHECKOUT_SESSION_ID}");
        var reopened=new StripeCheckoutRequests(db,gateway);
        assertEquals("cs_original",gateway.frozenCheckout(StripeCheckoutRequests.MEMBERSHIP,"original",reopened.find(StripeCheckoutRequests.MEMBERSHIP,"original")).path("id").asString());
        assertEquals(sent.get(0),sent.get(1));assertEquals("false",sent.get(1).get("adaptive_pricing[enabled]"));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->store.save(StripeCheckoutRequests.MEMBERSHIP,"original",fields));
    }

    @Test void everyNewPackStepFreezesTheQuotedTotalAndDisablesBuyerPaidConversionFees() {
        var db=database(true);
        var gateway=new StripeCheckoutGateway(json,(m,p,f)->{throw new AssertionError("No HTTP needed to reserve a request");},"acct_offline12345678","whsec_fixture");
        var store=new StripeCheckoutRequests(db,gateway);
        for(int step=1;step<=10;step++) {
            String id="pack-"+step;
            store.save(StripeCheckoutRequests.PACK,id,gateway.packRequest(id,"credits",BigDecimal.valueOf(13L*step),"USD","card","paid-period",10000));
            var saved=store.find(StripeCheckoutRequests.PACK,id);
            assertEquals(Integer.toString(1300*step),saved.get("line_items[0][price_data][unit_amount]"));
            assertEquals("inclusive",saved.get("line_items[0][price_data][tax_behavior]"));
            assertEquals("false",saved.get("adaptive_pricing[enabled]"));
        }
    }

    @Test void requestsAreMerchantScopedAndAnOldSchemaCannotReserveNewPayments() {
        var db=database(true);
        var one=new StripeCheckoutGateway(json,(m,p,f)->null,"acct_offline12345678","whsec_fixture");
        var two=new StripeCheckoutGateway(json,(m,p,f)->null,"acct_other12345678","whsec_fixture");
        var store=new StripeCheckoutRequests(db,one);
        store.save(StripeCheckoutRequests.MEMBERSHIP,"owner",one.membershipRequest("owner","price_one",1234,"card"));
        assertEquals(409,assertThrows(org.springframework.web.server.ResponseStatusException.class,
            ()->new StripeCheckoutRequests(db,two).find(StripeCheckoutRequests.MEMBERSHIP,"owner")).getStatusCode().value());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->new StripeCheckoutRequests(database(false),one).requireInstalled());
    }
}
