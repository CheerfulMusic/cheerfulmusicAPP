package com.qingfeng.music.server.operations;

import com.qingfeng.music.infrastructure.persistence.credits.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:user_entitlement_http;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.main.allow-bean-definition-overriding=true",
    "server.address=127.0.0.1","qingfeng.operations.enabled=true","qingfeng.operations.employee-login.enabled=true",
    "qingfeng.operations.user-entitlements.enabled=true","qingfeng.invite-gate.enabled=false","qingfeng.membership.access-enabled=true",
    "spring.sql.init.schema-locations=classpath:db/test/audio_version_annotations.sql,classpath:db/test/user_entitlement_ledger.sql,classpath:db/migration/V68__membership_credit_periods.sql,classpath:db/migration/V69__stripe_membership_checkout.sql,classpath:db/migration/V71__manual_user_entitlements.sql,classpath:db/operations/V1__editorial.sql,classpath:db/operations/V7__employee_rbac.sql,classpath:db/operations/V8__employee_passwords.sql,classpath:db/operations/V9__summit_reward_permission.sql,classpath:db/operations/V10__user_entitlement_permissions.sql"
}) @ActiveProfiles("test")
class UserEntitlementHttpTest {
    @Autowired JdbcTemplate db; @Autowired TransactionTemplate tx; @Autowired StaffPasswords passwords;
    @MockitoBean(name="creditsLedger") JdbcFencedCreditsLedger ledger;
    @Value("${local.server.port}") int port;
    private final ObjectMapper json=new ObjectMapper();
    record Browser(HttpClient http,CookieManager cookies) {}
    @BeforeEach void realIsolatedLedger() {
        var real=new JdbcFencedCreditsLedger(new JdbcCreditsLedger(db,tx),db,tx);
        when(ledger.hasMembershipPeriods()).thenReturn(true);
        when(ledger.balances(anyString())).thenAnswer(call->real.balances(call.getArgument(0)));
        when(ledger.balance(anyString())).thenAnswer(call->real.balance(call.getArgument(0)));
        when(ledger.membershipPeriods()).thenReturn(real.membershipPeriods());
        doAnswer(call->{real.credit(call.getArgument(0),call.getArgument(1),call.getArgument(2));return null;}).when(ledger).credit(anyString(),anyLong(),anyString());
    }
    @Test void actualSessionCsrfPermissionsReceiptsAndCustomerMembershipProjection() throws Exception {
        String owner=UUID.randomUUID().toString(),staffId=UUID.randomUUID().toString(),password="FixturePassword_123";
        db.update("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)",owner);
        db.update("INSERT INTO creator_google_identity VALUES(?,?,?,'礼品用户',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","f".repeat(64),owner,"gift@example.test");
        db.update("INSERT INTO ops_staff(id,identity_key,display_name) VALUES(?,?,?)",staffId,StaffPasswords.identity(staffId),"权益管理员");
        db.update("INSERT INTO ops_staff_password(staff_id,username,password_hash) VALUES(?,?,?)",staffId,"entitlement.staff",passwords.hash(password));
        db.update("INSERT INTO ops_access_employee(staff_id) VALUES(?)",staffId);
        var anonymous=browser();String path="/api/admin/user-entitlements/users/"+owner;
        assertEquals(401,get(anonymous,path).statusCode());
        var staff=browser();login(staff,password);
        assertEquals(403,get(staff,path).statusCode());
        for(String permission:List.of("USER_ENTITLEMENTS_VIEW","USER_CREDITS_GRANT","USER_ENTITLEMENTS_AUDIT"))
            db.update("INSERT INTO ops_access_employee_permission VALUES(?,?)",staffId,permission);
        var session=ok(get(staff,"/api/admin/session"));String csrf=session.path("csrfToken").asString();
        assertTrue(session.path("employee").path("canGrantUserCredits").asBoolean());
        assertFalse(session.path("employee").path("canGrantUserMembership").asBoolean());
        var input=Map.of("kind","CREDITS","amount",100,"days",0,"reason","COMPENSATION","note","人工补偿");
        assertEquals(403,post(staff,path+"/preview",input,null).statusCode());
        var preview=ok(post(staff,path+"/preview",input,csrf));
        var command=Map.of("requestId",preview.path("requestId").asString(),"stateKey",preview.path("stateKey").asString(),"input",input);
        var receipt=ok(post(staff,path+"/grant",command,csrf));
        assertEquals(100,receipt.path("balanceAfter").asLong());assertTrue(receipt.path("endsAt").isNull());
        assertEquals(receipt,ok(post(staff,path+"/grant",command,csrf)));
        assertEquals(1,ok(get(staff,"/api/admin/user-entitlements/history?owner="+owner)).path("items").size());
        var member=Map.of("kind","MEMBERSHIP","amount",0,"plan","basic","days",30,"reason","OPERATIONS","note","赠送时长");
        assertEquals(403,post(staff,path+"/preview",member,csrf).statusCode());
        db.update("INSERT INTO ops_access_employee_permission VALUES(?,'USER_MEMBERSHIP_GRANT')",staffId);
        var gift=ok(post(staff,path+"/preview",member,csrf));
        var grant=ok(post(staff,path+"/grant",Map.of("requestId",gift.path("requestId").asString(),"stateKey",gift.path("stateKey").asString(),"input",member),csrf));
        assertEquals(100,grant.path("balanceAfter").asLong());assertEquals(0,grant.path("amount").asLong());
        assertEquals(grant,ok(get(staff,path+"/operations/"+grant.path("requestId").asString())));
        // Customer entitlement checks use the same stored gift without a paid invoice.
        assertNotNull(new com.qingfeng.music.server.download.MusicMembershipAccess(db,true).paidUntil(owner));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM membership_period",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stripe_membership_checkout",Integer.class));
        db.update("DELETE FROM ops_access_employee_permission WHERE staff_id=? AND permission='USER_CREDITS_GRANT'",staffId);
        assertEquals(403,post(staff,path+"/grant",command,csrf).statusCode());
        db.update("DELETE FROM ops_access_employee_permission WHERE staff_id=? AND permission='USER_ENTITLEMENTS_AUDIT'",staffId);
        assertEquals(403,get(staff,"/api/admin/user-entitlements/history?owner="+owner).statusCode());
        assertEquals(grant,ok(get(staff,path+"/operations/"+grant.path("requestId").asString())));
        assertEquals(404,get(staff,"/api/admin/user-entitlements/users/"+UUID.randomUUID()+"/operations/"+grant.path("requestId").asString()).statusCode());
        db.update("DELETE FROM ops_access_employee_permission WHERE staff_id=? AND permission='USER_MEMBERSHIP_GRANT'",staffId);
        assertEquals(403,get(staff,path+"/operations/"+grant.path("requestId").asString()).statusCode());
    }
    private Browser browser(){var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);return new Browser(HttpClient.newBuilder().cookieHandler(cookies).build(),cookies);}
    private URI uri(String path){return URI.create("http://127.0.0.1:"+port+path);}
    private HttpResponse<String> get(Browser b,String path)throws Exception{return b.http().send(HttpRequest.newBuilder(uri(path)).GET().build(),HttpResponse.BodyHandlers.ofString());}
    private HttpResponse<String> post(Browser b,String path,Object body,String csrf)throws Exception {
        var request=HttpRequest.newBuilder(uri(path)).header("Content-Type","application/json");
        if(csrf!=null)request.header("X-CSRF-TOKEN",csrf);
        return b.http().send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response){assertEquals(200,response.statusCode(),response.body());return json.readTree(response.body());}
    private void login(Browser b,String password)throws Exception {
        var match=java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(get(b,StaffPasswords.PATH).body());assertTrue(match.find());
        String body="username=entitlement.staff&password="+URLEncoder.encode(password,StandardCharsets.UTF_8)+"&_csrf="+URLEncoder.encode(match.group(1),StandardCharsets.UTF_8);
        var response=b.http().send(HttpRequest.newBuilder(uri(StaffPasswords.PATH)).header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(302,response.statusCode());assertFalse(response.headers().firstValue("Location").orElse("").contains("error"));
    }
}
