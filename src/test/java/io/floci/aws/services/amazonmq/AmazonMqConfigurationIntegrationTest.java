package io.floci.aws.services.amazonmq;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Amazon MQ and MSK both serve {@code /v1/configurations}; the SigV4 signing service decides which one answers.
 */
@QuarkusTest
class AmazonMqConfigurationIntegrationTest {

    private static RequestSpecification signedFor(String service) {
        return signedFor(service, "us-east-1");
    }

    private static RequestSpecification signedFor(String service, String region) {
        return given()
                .contentType("application/json")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/" + region + "/" + service
                        + "/aws4_request, SignedHeaders=host, Signature=x");
    }

    @Test
    void configurationsAreScopedByRegion() {
        String id = create("mq-cfg-region");

        signedFor("mq", "eu-west-1")
        .when().get("/v1/configurations").then().statusCode(200)
            .body("configurations.id", not(hasItem(id)))
            .body("maxResults", equalTo(20));
        signedFor("mq", "eu-west-1")
        .when().get("/v1/configurations/{id}", id).then().statusCode(404);
        // The same name is free in another region.
        signedFor("mq", "eu-west-1")
            .body("{\"name\": \"mq-cfg-region\", \"engineType\": \"ACTIVEMQ\", \"engineVersion\": \"5.17.6\"}")
        .when().post("/v1/configurations").then().statusCode(200)
            .body("arn", containsString(":eu-west-1:"))
            .body("authenticationStrategy", equalTo("SIMPLE"));
        signedFor("mq")
        .when().get("/v1/configurations").then().statusCode(200)
            .body("configurations.id", hasItem(id));
    }

    @Test
    void configurationsAreScopedByAccount() {
        String id = create("mq-cfg-account");
        String arn = signedFor("mq").when().get("/v1/configurations/{id}", id).path("arn");
        String other = "AWS4-HMAC-SHA256 Credential=000000000002/20260101/us-east-1/mq/aws4_request, "
                + "SignedHeaders=host, Signature=x";

        given().contentType("application/json").header("Authorization", other)
        .when().get("/v1/configurations/{id}", id).then().statusCode(404);
        given().contentType("application/json").header("Authorization", other)
        .when().get("/v1/configurations").then().statusCode(200)
            .body("configurations.id", not(hasItem(id)));
        given().contentType("application/json").header("Authorization", other)
        .when().delete("/v1/configurations/{id}", id).then().statusCode(404);
        given().contentType("application/json").header("Authorization", other)
        .when().get("/v1/tags/{arn}", arn).then().statusCode(404);
        signedFor("mq").when().get("/v1/configurations/{id}", id).then().statusCode(200);
        // A deleted id is a conflict for its own account only; another account never held it.
        signedFor("mq").when().delete("/v1/configurations/{id}", id).then().statusCode(200);
        given().contentType("application/json").header("Authorization", other)
            .body("{\"data\": \"" + b64("<broker/>") + "\"}")
        .when().put("/v1/configurations/{id}", id).then().statusCode(404);
    }

    @Test
    void authenticationStrategyIsAnEnum() {
        signedFor("mq")
            .body("{\"name\": \"mq-cfg-auth\", \"engineType\": \"ACTIVEMQ\", \"authenticationStrategy\": \"KERBEROS\"}")
        .when().post("/v1/configurations").then().statusCode(400)
            .body("__type", equalTo("BadRequestException"));
        signedFor("mq")
            .body("{\"name\": \"mq-cfg-auth\", \"engineType\": \"ACTIVEMQ\", \"authenticationStrategy\": \"LDAP\"}")
        .when().post("/v1/configurations").then().statusCode(200)
            .body("authenticationStrategy", equalTo("LDAP"));
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private String create(String name) {
        return signedFor("mq")
            .body("""
                {"name": "%s", "engineType": "ACTIVEMQ", "engineVersion": "5.17.6",
                 "authenticationStrategy": "SIMPLE", "tags": {"env": "test"}}
                """.formatted(name))
        .when()
            .post("/v1/configurations")
        .then()
            .statusCode(200)
            .body("arn", containsString(":configuration:c-"))
            .body("name", equalTo(name))
            .body("authenticationStrategy", equalTo("SIMPLE"))
            .body("latestRevision.revision", equalTo(1))
            .extract().path("id");
    }

    @Test
    void configurationRoundTrip() {
        String id = create("mq-cfg-roundtrip");
        String xml = "<broker xmlns=\"http://activemq.apache.org/schema/core\"/>";

        signedFor("mq").body("{\"data\": \"" + b64(xml) + "\", \"description\": \"second\"}")
        .when()
            .put("/v1/configurations/{id}", id)
        .then()
            .statusCode(200)
            .body("id", equalTo(id))
            .body("latestRevision.revision", equalTo(2))
            .body("latestRevision.description", equalTo("second"));

        signedFor("mq")
        .when()
            .get("/v1/configurations/{id}", id)
        .then()
            .statusCode(200)
            .body("name", equalTo("mq-cfg-roundtrip"))
            .body("engineType", equalTo("ActiveMQ"))
            .body("engineVersion", equalTo("5.17.6"))
            .body("description", equalTo("second"))
            .body("latestRevision.revision", equalTo(2))
            .body("tags.env", equalTo("test"));

        signedFor("mq")
        .when()
            .get("/v1/configurations/{id}/revisions/2", id)
        .then()
            .statusCode(200)
            .body("configurationId", equalTo(id))
            .body("data", equalTo(b64(xml)));

        signedFor("mq")
        .when()
            .get("/v1/configurations/{id}/revisions", id)
        .then()
            .statusCode(200)
            .body("revisions.revision", hasItem(1))
            .body("revisions.revision", hasItem(2));

        signedFor("mq")
        .when()
            .get("/v1/configurations")
        .then()
            .statusCode(200)
            .body("configurations.id", hasItem(id));

        signedFor("mq")
        .when()
            .delete("/v1/configurations/{id}", id)
        .then()
            .statusCode(200)
            .body("configurationId", equalTo(id));

        signedFor("mq")
        .when()
            .get("/v1/configurations/{id}", id)
        .then()
            .statusCode(404)
            .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void tagsOnConfigurationArn() {
        String id = create("mq-cfg-tags");
        String arn = signedFor("mq").when().get("/v1/configurations/{id}", id).path("arn");

        signedFor("mq").body("{\"tags\": {\"team\": \"a\"}}")
        .when().post("/v1/tags/{arn}", arn).then().statusCode(204);
        signedFor("mq")
        .when().get("/v1/tags/{arn}", arn).then().statusCode(200)
            .body("tags.team", equalTo("a"))
            .body("tags.env", equalTo("test"));
        signedFor("mq")
        .when().queryParam("tagKeys", "env").delete("/v1/tags/{arn}", arn).then().statusCode(204);
        signedFor("mq")
        .when().get("/v1/tags/{arn}", arn).then().statusCode(200)
            .body("tags.team", equalTo("a"))
            .body("tags.env", nullValue());
    }

    @Test
    void createWithoutEngineVersionDefaultsIt() {
        signedFor("mq").body("{\"name\": \"mq-cfg-nover\", \"engineType\": \"ACTIVEMQ\"}")
        .when().post("/v1/configurations").then().statusCode(200)
            .extract().path("id");
        signedFor("mq")
        .when().get("/v1/configurations").then().statusCode(200)
            .body("configurations.find { it.name == 'mq-cfg-nover' }.engineVersion", equalTo("5.19"));
    }

    @Test
    void updateWithInvalidBase64Is400() {
        String id = create("mq-cfg-badb64");
        signedFor("mq").body("{\"data\": \"not base64!\", \"description\": \"x\"}")
        .when().put("/v1/configurations/{id}", id).then().statusCode(400)
            .body("__type", equalTo("BadRequestException"))
            .body("message", equalTo("Make sure your configuration data is base64-encoded."));
    }

    @Test
    void createdIsIsoInstant() {
        String id = create("mq-cfg-created");
        String created = signedFor("mq").when().get("/v1/configurations/{id}", id).path("created");
        Instant.parse(created);
    }

    @Test
    void unknownRevisionIs404() {
        String id = create("mq-cfg-norev");
        signedFor("mq")
        .when().get("/v1/configurations/{id}/revisions/99", id).then().statusCode(404)
            .body("__type", equalTo("NotFoundException"))
            .body("message", equalTo("Configuration revision [99] of configuration ID [" + id
                    + "] can't be found. Make sure it exists."));
        signedFor("mq")
        .when().get("/v1/configurations/{id}/revisions/abc", id).then().statusCode(404)
            .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void duplicateNameIsAllowedWithDistinctIds() {
        String first = create("mq-cfg-dup");
        String second = create("mq-cfg-dup");
        assertNotEquals(first, second);
        signedFor("mq").when().get("/v1/configurations").then().statusCode(200)
            .body("configurations.findAll { it.name == 'mq-cfg-dup' }.size()", equalTo(2));
    }

    @Test
    void notFoundAndConflictMessagesMatchAws() {
        String bogus = "c-00000000-0000-0000-0000-000000000000";
        signedFor("mq").when().get("/v1/configurations/{id}", bogus).then().statusCode(404)
            .body("message", equalTo("Configuration ID [" + bogus + "] can't be found. Make sure it exists."));
        signedFor("mq").body("{\"data\": \"" + b64("<broker/>") + "\"}")
        .when().put("/v1/configurations/{id}", bogus).then().statusCode(404)
            .body("__type", equalTo("NotFoundException"))
            .body("message", equalTo("Configuration ID [" + bogus
                    + "] could not be found. Check the ID and try again."));

        String id = create("mq-cfg-gone");
        signedFor("mq").when().delete("/v1/configurations/{id}", id).then().statusCode(200);
        signedFor("mq").when().get("/v1/configurations/{id}", id).then().statusCode(404)
            .body("message", equalTo("Configuration ID [" + id + "] can't be found. Make sure it exists."));
        signedFor("mq").body("{\"data\": \"" + b64("<broker/>") + "\"}")
        .when().put("/v1/configurations/{id}", id).then().statusCode(409)
            .body("__type", equalTo("ConflictException"))
            .body("message", equalTo("Concurrent update to Configuration [" + id
                    + "]. Retry to create a new revision."));
    }

    @Test
    void deletedIdTombstoneIsScopedByRegion() {
        String id = create("mq-cfg-gone-region");
        signedFor("mq").when().delete("/v1/configurations/{id}", id).then().statusCode(200);
        String body = "{\"data\": \"" + b64("<broker/>") + "\"}";
        signedFor("mq", "eu-west-1").body(body)
        .when().put("/v1/configurations/{id}", id).then().statusCode(404)
            .body("__type", equalTo("NotFoundException"));
        signedFor("mq").body(body)
        .when().put("/v1/configurations/{id}", id).then().statusCode(409)
            .body("__type", equalTo("ConflictException"));
    }

    @Test
    void invalidNameMessageMatchesAws() {
        signedFor("mq").body("{\"name\": \"bad name!\", \"engineType\": \"ACTIVEMQ\"}")
        .when().post("/v1/configurations").then().statusCode(400)
            .body("__type", equalTo("BadRequestException"))
            .body("message", equalTo("Make sure your Configuration name only contains valid characters."));
    }

    @Test
    void tagsOnMissingArnAreNotFound() {
        signedFor("mq").body("{\"tags\": {\"k\": \"v\"}}")
        .when().post("/v1/tags/{arn}", "arn:aws:mq:us-east-1:000000000000:configuration:c-nope")
        .then().statusCode(404)
            .body("__type", equalTo("NotFoundException"))
            .body("message", equalTo("Resource was not found"));
    }

    @Test
    void updateResponseIncludesAuthenticationStrategy() {
        String id = create("mq-cfg-updauth");
        signedFor("mq").body("{\"data\": \"" + b64("<broker/>") + "\"}")
        .when().put("/v1/configurations/{id}", id).then().statusCode(200)
            .body("authenticationStrategy", equalTo("SIMPLE"));
    }

    @Test
    void kafkaSignedRequestsStillReachMsk() {
        String properties = b64("auto.create.topics.enable=true");

        String arn = signedFor("kafka")
            .body("""
                {"name": "mq-split-msk", "kafkaVersions": ["3.6.0"], "serverProperties": "%s"}
                """.formatted(properties))
        .when()
            .post("/v1/configurations")
        .then()
            .statusCode(200)
            .body("arn", containsString(":kafka:"))
            .extract().path("arn");

        signedFor("kafka")
        .when()
            .get("/v1/configurations")
        .then()
            .statusCode(200)
            .body("configurations.name", hasItem("mq-split-msk"));

        // The MQ listing must not contain the MSK configuration, nor the MSK listing the MQ ones.
        signedFor("mq")
        .when()
            .get("/v1/configurations")
        .then()
            .statusCode(200)
            .body("configurations.name", not(hasItem("mq-split-msk")));

        signedFor("kafka").when().delete("/v1/configurations/{arn}", arn).then().statusCode(200);
    }

    @Test
    void internalPrefixIsNotReachableUnlessSignedForMq() {
        given().when().get("/_mq/v1/configurations").then().statusCode(400);
    }
}
