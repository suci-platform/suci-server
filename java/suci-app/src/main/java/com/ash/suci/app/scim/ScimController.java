// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import com.ash.suci.app.security.Principal;
import com.ash.suci.app.security.TokenFilter;
import com.ash.suci.persistence.PgScim;
import com.ash.suci.persistence.PgScim.GroupResult;
import com.ash.suci.persistence.PgScim.GroupRow;
import com.ash.suci.persistence.PgScim.MemberOp;
import com.ash.suci.persistence.PgScim.UserRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SCIM 2.0 (RFC 7643/7644) for the bank's identity provider, as Entra ID drives it: Users and Groups with filters, paging and PATCH.
 * It changes people, groups and membership only; rights come from roles given to groups by people, through four eyes. The token filter
 * decides who may call (a provisioner's access key, and only here); this class trusts nothing else and refuses a call the filter did not mark.
 */
@RestController
public class ScimController {

    static final String BASE = "/api/v1/scim/v2";
    static final MediaType SCIM = MediaType.parseMediaType("application/scim+json");
    static final String USER_URN = "urn:ietf:params:scim:schemas:core:2.0:User";
    static final String GROUP_URN = "urn:ietf:params:scim:schemas:core:2.0:Group";
    static final String LIST_URN = "urn:ietf:params:scim:api:messages:2.0:ListResponse";
    static final String PATCH_URN = "urn:ietf:params:scim:api:messages:2.0:PatchOp";
    static final String ERROR_URN = "urn:ietf:params:scim:api:messages:2.0:Error";
    static final int MAX_COUNT = 200;
    private static final Pattern MEMBER_PATH = Pattern.compile("^members\\[\\s*value\\s+eq\\s+\"((?:[^\"\\\\]|\\\\.)*)\"\\s*\\]$", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMAIL_PATH = Pattern.compile("^emails(\\[[^\\]]*\\])?(\\.value)?$", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgScim scim;

    public ScimController(PgScim scim) {
        this.scim = scim;
    }

    // ---------------------------------------------------------------------------------------------------------------------- discovery

    @GetMapping(BASE + "/ServiceProviderConfig")
    public ResponseEntity<String> config(HttpServletRequest req) {
        caller(req);
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add("urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig");
        o.putObject("patch").put("supported", true);
        o.putObject("bulk").put("supported", false).put("maxOperations", 0).put("maxPayloadSize", 0);
        o.putObject("filter").put("supported", true).put("maxResults", MAX_COUNT);
        o.putObject("changePassword").put("supported", false);
        o.putObject("sort").put("supported", false);
        o.putObject("etag").put("supported", false);
        o.putArray("authenticationSchemes").addObject().put("type", "oauthbearertoken").put("name", "Access key")
                .put("description", "A SERVICE principal's access key (Authorization: Bearer suci_ak_...) holding scim.provision").put("primary", true);
        o.putObject("meta").put("resourceType", "ServiceProviderConfig").put("location", location(req, "/ServiceProviderConfig"));
        return ok(o);
    }

    @GetMapping(BASE + "/ResourceTypes")
    public ResponseEntity<String> resourceTypes(HttpServletRequest req) {
        caller(req);
        ArrayNode all = JSON.createArrayNode();
        all.add(resourceType(req, "User", "/Users", USER_URN, "User"));
        all.add(resourceType(req, "Group", "/Groups", GROUP_URN, "Group"));
        return ok(list(all, all.size(), 1));
    }

    @GetMapping(BASE + "/ResourceTypes/{id}")
    public ResponseEntity<String> resourceType(@PathVariable("id") String id, HttpServletRequest req) {
        caller(req);
        return switch (id) {
            case "User" -> ok(resourceType(req, "User", "/Users", USER_URN, "User"));
            case "Group" -> ok(resourceType(req, "Group", "/Groups", GROUP_URN, "Group"));
            default -> throw new PgScim.Refusal(404, null, "there is no such resource type");
        };
    }

    @GetMapping(BASE + "/Schemas")
    public ResponseEntity<String> schemas(HttpServletRequest req) {
        caller(req);
        ArrayNode all = JSON.createArrayNode();
        all.add(userSchema());
        all.add(groupSchema());
        return ok(list(all, all.size(), 1));
    }

    @GetMapping(BASE + "/Schemas/{id}")
    public ResponseEntity<String> schema(@PathVariable("id") String id, HttpServletRequest req) {
        caller(req);
        if (USER_URN.equals(id)) {
            return ok(userSchema());
        }
        if (GROUP_URN.equals(id)) {
            return ok(groupSchema());
        }
        throw new PgScim.Refusal(404, null, "there is no such schema");
    }

    private static ObjectNode resourceType(HttpServletRequest req, String id, String endpoint, String schema, String name) {
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add("urn:ietf:params:scim:schemas:core:2.0:ResourceType");
        o.put("id", id).put("name", name).put("endpoint", endpoint).put("schema", schema);
        o.putObject("meta").put("resourceType", "ResourceType").put("location", location(req, "/ResourceTypes/" + id));
        return o;
    }

    private static ObjectNode userSchema() {
        ObjectNode o = JSON.createObjectNode();
        o.put("id", USER_URN).put("name", "User").put("description", "A person");
        ArrayNode a = o.putArray("attributes");
        attr(a, "userName", "string", false, true, "server");
        attr(a, "externalId", "string", false, false, "none");
        attr(a, "displayName", "string", false, false, "none");
        attr(a, "name", "complex", false, false, "none");
        attr(a, "emails", "complex", true, false, "none");
        attr(a, "active", "boolean", false, false, "none");
        attr(a, "groups", "complex", true, false, "none").put("mutability", "readOnly");
        return o;
    }

    private static ObjectNode groupSchema() {
        ObjectNode o = JSON.createObjectNode();
        o.put("id", GROUP_URN).put("name", "Group").put("description", "A group of people; it grants nothing until a role is assigned to it");
        ArrayNode a = o.putArray("attributes");
        attr(a, "displayName", "string", false, true, "none");
        attr(a, "externalId", "string", false, false, "none");
        attr(a, "members", "complex", true, false, "none");
        return o;
    }

    private static ObjectNode attr(ArrayNode a, String name, String type, boolean multi, boolean required, String uniqueness) {
        ObjectNode n = a.addObject();
        n.put("name", name).put("type", type).put("multiValued", multi).put("required", required).put("mutability", "readWrite")
                .put("returned", "default").put("uniqueness", uniqueness);
        return n;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- users

    @GetMapping(BASE + "/Users")
    public ResponseEntity<String> users(@RequestParam(name = "filter", required = false) String filter,
            @RequestParam(name = "startIndex", required = false) String startIndex, @RequestParam(name = "count", required = false) String count,
            HttpServletRequest req) {
        caller(req);
        int start = number(startIndex, 1, 1, Integer.MAX_VALUE / 2), n = number(count, 100, 0, MAX_COUNT);
        PgScim.Page<UserRow> page = scim.users(parseFilter(filter), start, n);
        ArrayNode items = JSON.createArrayNode();
        page.items().forEach(u -> items.add(userJson(req, u)));
        return ok(list(items, page.total(), start));
    }

    @GetMapping(BASE + "/Users/{id}")
    public ResponseEntity<String> user(@PathVariable("id") String id, HttpServletRequest req) {
        caller(req);
        return ok(userJson(req, scim.user(id).orElseThrow(() -> new PgScim.Refusal(404, null, "there is no such user"))));
    }

    @PostMapping(BASE + "/Users")
    public ResponseEntity<String> createUser(@RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        JsonNode in = parse(body);
        Map<String, Object> f = userFields(in, true);
        if (!(f.get("userName") instanceof String name)) {
            throw new PgScim.Refusal(400, "invalidValue", "userName is required");
        }
        UserRow u = scim.createUser(by, (String) f.get("externalId"), name, (String) f.get("displayName"), (String) f.get("email"),
                !Boolean.FALSE.equals(f.get("active")));
        return ResponseEntity.status(HttpStatus.CREATED).contentType(SCIM).header(HttpHeaders.LOCATION, location(req, "/Users/" + u.id())).body(userJson(req, u).toString());
    }

    @PutMapping(BASE + "/Users/{id}")
    public ResponseEntity<String> replaceUser(@PathVariable("id") String id, @RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        Map<String, Object> f = userFields(parse(body), true);
        if (!(f.get("userName") instanceof String)) {
            throw new PgScim.Refusal(400, "invalidValue", "userName is required");
        }
        // PUT replaces what it names; an absent externalId, email or active is left alone rather than cleared (never reactivates by omission)
        return ok(userJson(req, scim.updateUser(by, id, f)));
    }

    @PatchMapping(BASE + "/Users/{id}")
    public ResponseEntity<String> patchUser(@PathVariable("id") String id, @RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        UserRow now = scim.user(id).orElseThrow(() -> new PgScim.Refusal(404, null, "there is no such user"));
        Map<String, Object> f = new LinkedHashMap<>();
        Map<String, String> name = new LinkedHashMap<>();
        for (JsonNode op : operations(parse(body))) {
            String kind = opKind(op);
            JsonNode value = op.get("value");
            JsonNode path = op.get("path");
            if (path == null || path.isNull() || path.asText().isBlank()) {
                if (!(value instanceof ObjectNode obj) || "remove".equals(kind)) {
                    throw new PgScim.Refusal(400, "noTarget", "an operation without a path carries an object of attributes to add or replace");
                }
                obj.fields().forEachRemaining(e -> userAttribute(f, name, e.getKey(), e.getValue(), false));
            } else {
                userAttribute(f, name, path.asText(), value, "remove".equals(kind));
            }
        }
        composeName(f, name, now.displayName());
        if (f.isEmpty()) {
            return ok(userJson(req, now));
        }
        return ok(userJson(req, scim.updateUser(by, id, f)));
    }

    @DeleteMapping(BASE + "/Users/{id}")
    public ResponseEntity<Void> deleteUser(@PathVariable("id") String id, HttpServletRequest req) {
        scim.deleteUser(caller(req), id);
        return ResponseEntity.noContent().build();
    }

    /** The columns a User body names (a key with a null value clears it); {@code full} for POST and PUT. */
    private static Map<String, Object> userFields(JsonNode in, boolean full) {
        Map<String, Object> f = new LinkedHashMap<>();
        Map<String, String> name = new LinkedHashMap<>();
        in.fields().forEachRemaining(e -> {
            if (!"schemas".equals(e.getKey()) && !"id".equals(e.getKey()) && !"meta".equals(e.getKey()) && !"groups".equals(e.getKey())) {
                try {
                    userAttribute(f, name, e.getKey(), e.getValue(), false);
                } catch (PgScim.Refusal r) {
                    if (!"invalidPath".equals(r.scimType())) {
                        throw r;                                  // an attribute SCIM does not keep (phones, addresses, ...) is ignored in a full body
                    }
                }
            }
        });
        composeName(f, name, null);
        return f;
    }

    private static void userAttribute(Map<String, Object> f, Map<String, String> name, String rawPath, JsonNode value, boolean remove) {
        String path = rawPath.startsWith(USER_URN + ":") ? rawPath.substring(USER_URN.length() + 1) : rawPath;
        String key = path.toLowerCase(Locale.ROOT);
        switch (key) {
            case "active" -> {
                if (remove) {
                    throw new PgScim.Refusal(400, "mutability", "active cannot be removed; replace it");
                }
                f.put("active", bool(value));
            }
            case "username" -> f.put("userName", string(value, remove, "userName", false));
            case "displayname" -> f.put("displayName", string(value, remove, "displayName", false));
            case "externalid" -> f.put("externalId", string(value, remove, "externalId", true));
            case "name" -> {
                if (remove) {
                    throw new PgScim.Refusal(400, "mutability", "name cannot be removed");
                }
                if (value == null || !value.isObject()) {
                    throw new PgScim.Refusal(400, "invalidValue", "name is an object");
                }
                value.fields().forEachRemaining(e -> name.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().isNull() ? "" : e.getValue().asText()));
            }
            case "name.givenname", "name.familyname", "name.formatted" -> name.put(key.substring(5), string(value, remove, key, true) == null ? "" : value.asText());
            default -> {
                if (EMAIL_PATH.matcher(path).matches()) {
                    f.put("email", remove ? null : email(value));
                } else {
                    throw new PgScim.Refusal(400, "invalidPath", "cannot change " + rawPath);
                }
            }
        }
    }

    private static void composeName(Map<String, Object> f, Map<String, String> name, String existing) {
        if (name.isEmpty() || f.containsKey("displayName")) {
            return;
        }
        String formatted = name.get("formatted"), given = name.getOrDefault("givenname", ""), family = name.getOrDefault("familyname", "");
        if (formatted != null && !formatted.isBlank()) {
            f.put("displayName", formatted);
        } else if (!given.isBlank() && !family.isBlank()) {
            f.put("displayName", given.strip() + " " + family.strip());
        } else if (!given.isBlank() || !family.isBlank()) {
            if (existing == null) {
                f.put("displayName", (given + " " + family).strip());
            } else {
                throw new PgScim.Refusal(400, "invalidValue", "send givenName and familyName together");
            }
        }
    }

    private static String email(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isArray()) {
            String first = null;
            for (JsonNode e : value) {
                String v = e.isObject() && e.path("value").isTextual() ? e.get("value").asText() : null;
                if (v == null) {
                    throw new PgScim.Refusal(400, "invalidValue", "an email has a value");
                }
                if (e.path("primary").asBoolean(false)) {
                    return v;
                }
                first = first == null ? v : first;
            }
            return first;
        }
        throw new PgScim.Refusal(400, "invalidValue", "emails is a list");
    }

    private static ObjectNode userJson(HttpServletRequest req, UserRow u) {
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add(USER_URN);
        o.put("id", u.id());
        if (u.externalId() != null) {
            o.put("externalId", u.externalId());
        }
        o.put("userName", u.userName());
        o.put("displayName", u.displayName());
        o.putObject("name").put("formatted", u.displayName());
        if (u.email() != null) {
            o.putArray("emails").addObject().put("value", u.email()).put("type", "work").put("primary", true);
        }
        o.put("active", u.active());
        ArrayNode groups = o.putArray("groups");
        u.groups().forEach(g -> groups.addObject().put("value", g).put("$ref", location(req, "/Groups/" + g)).put("type", "direct"));
        o.putObject("meta").put("resourceType", "User").put("created", u.created().toString()).put("lastModified", u.modified().toString())
                .put("location", location(req, "/Users/" + u.id())).put("version", "W/\"" + u.version() + "\"");
        return o;
    }

    // --------------------------------------------------------------------------------------------------------------------------- groups

    @GetMapping(BASE + "/Groups")
    public ResponseEntity<String> groups(@RequestParam(name = "filter", required = false) String filter,
            @RequestParam(name = "startIndex", required = false) String startIndex, @RequestParam(name = "count", required = false) String count,
            HttpServletRequest req) {
        caller(req);
        int start = number(startIndex, 1, 1, Integer.MAX_VALUE / 2), n = number(count, 100, 0, MAX_COUNT);
        PgScim.Page<GroupRow> page = scim.groups(parseFilter(filter), start, n);
        ArrayNode items = JSON.createArrayNode();
        page.items().forEach(g -> items.add(groupJson(req, g)));
        return ok(list(items, page.total(), start));
    }

    @GetMapping(BASE + "/Groups/{id}")
    public ResponseEntity<String> group(@PathVariable("id") String id, HttpServletRequest req) {
        caller(req);
        return ok(groupJson(req, scim.group(id).orElseThrow(() -> new PgScim.Refusal(404, null, "there is no such group"))));
    }

    @PostMapping(BASE + "/Groups")
    public ResponseEntity<String> createGroup(@RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        JsonNode in = parse(body);
        GroupResult r = scim.createGroup(by, optText(in, "externalId"), optText(in, "displayName"), memberIds(in.get("members")));
        return ResponseEntity.status(HttpStatus.CREATED).contentType(SCIM).header(HttpHeaders.LOCATION, location(req, "/Groups/" + r.group().id()))
                .headers(pending(r)).body(groupJson(req, r.group()).toString());
    }

    @PutMapping(BASE + "/Groups/{id}")
    public ResponseEntity<String> replaceGroup(@PathVariable("id") String id, @RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        JsonNode in = parse(body);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("displayName", optText(in, "displayName"));
        if (in.has("externalId")) {
            f.put("externalId", optText(in, "externalId"));
        }
        GroupResult r = scim.updateGroup(by, id, f, List.of(MemberOp.replace(memberIds(in.get("members")))));
        return ResponseEntity.ok().contentType(SCIM).headers(pending(r)).body(groupJson(req, r.group()).toString());
    }

    @PatchMapping(BASE + "/Groups/{id}")
    public ResponseEntity<String> patchGroup(@PathVariable("id") String id, @RequestBody(required = false) String body, HttpServletRequest req) {
        String by = caller(req);
        Map<String, Object> f = new LinkedHashMap<>();
        List<MemberOp> ops = new ArrayList<>();
        for (JsonNode op : operations(parse(body))) {
            String kind = opKind(op);
            JsonNode value = op.get("value");
            JsonNode path = op.get("path");
            if (path == null || path.isNull() || path.asText().isBlank()) {
                if (!(value instanceof ObjectNode obj) || "remove".equals(kind)) {
                    throw new PgScim.Refusal(400, "noTarget", "an operation without a path carries an object of attributes to add or replace");
                }
                obj.fields().forEachRemaining(e -> groupAttribute(f, ops, e.getKey(), e.getValue(), kind));
            } else {
                groupAttribute(f, ops, path.asText(), value, kind);
            }
        }
        GroupResult r = scim.updateGroup(by, id, f, ops);
        return ResponseEntity.ok().contentType(SCIM).headers(pending(r)).body(groupJson(req, r.group()).toString());
    }

    @DeleteMapping(BASE + "/Groups/{id}")
    public ResponseEntity<Void> deleteGroup(@PathVariable("id") String id, HttpServletRequest req) {
        scim.deleteGroup(caller(req), id);
        return ResponseEntity.noContent().build();
    }

    private static void groupAttribute(Map<String, Object> f, List<MemberOp> ops, String rawPath, JsonNode value, String kind) {
        String path = rawPath.startsWith(GROUP_URN + ":") ? rawPath.substring(GROUP_URN.length() + 1) : rawPath;
        Matcher m = MEMBER_PATH.matcher(path);
        if (m.matches()) {
            if (!"remove".equals(kind)) {
                throw new PgScim.Refusal(400, "invalidPath", "a member filter is for remove");
            }
            ops.add(MemberOp.remove(List.of(unescape(m.group(1)))));
            return;
        }
        switch (path.toLowerCase(Locale.ROOT)) {
            case "members" -> {
                if ("remove".equals(kind)) {
                    // with a value, those members; without one, all of them (RFC 7644 3.5.2.2)
                    ops.add(value == null || value.isNull() ? MemberOp.replace(List.of()) : MemberOp.remove(memberIds(value)));
                } else if ("add".equals(kind)) {
                    ops.add(MemberOp.add(memberIds(value)));
                } else {
                    ops.add(MemberOp.replace(memberIds(value)));
                }
            }
            case "displayname" -> f.put("displayName", string(value, "remove".equals(kind), "displayName", false));
            case "externalid" -> f.put("externalId", string(value, "remove".equals(kind), "externalId", true));
            default -> throw new PgScim.Refusal(400, "invalidPath", "cannot change " + rawPath);
        }
    }

    private static List<String> memberIds(JsonNode members) {
        List<String> out = new ArrayList<>();
        if (members == null || members.isNull()) {
            return out;
        }
        if (!members.isArray()) {
            throw new PgScim.Refusal(400, "invalidValue", "members is a list");
        }
        for (JsonNode m : members) {
            if (!m.isObject() || !m.path("value").isTextual() || m.get("value").asText().isBlank()) {
                throw new PgScim.Refusal(400, "invalidValue", "a member is {\"value\": id}");
            }
            out.add(m.get("value").asText());
        }
        return out;
    }

    private static ObjectNode groupJson(HttpServletRequest req, GroupRow g) {
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add(GROUP_URN);
        o.put("id", g.id());
        if (g.externalId() != null) {
            o.put("externalId", g.externalId());
        }
        o.put("displayName", g.displayName());
        ArrayNode members = o.putArray("members");
        g.members().forEach(m -> members.addObject().put("value", m).put("$ref", location(req, "/Users/" + m)).put("type", "User"));
        o.putObject("meta").put("resourceType", "Group").put("created", g.created().toString()).put("lastModified", g.created().toString())
                .put("location", location(req, "/Groups/" + g.id())).put("version", "W/\"" + g.version() + "\"");
        return o;
    }

    private static HttpHeaders pending(GroupResult r) {
        HttpHeaders h = new HttpHeaders();
        if (!r.pending().isEmpty()) {
            h.add("Suci-Approval-Pending", String.join(",", r.pending().stream().map(Object::toString).toList()));
        }
        return h;
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    /** The provisioner calling, as the token filter vouched for; anything else is refused here too. */
    private static String caller(HttpServletRequest req) {
        if (!Boolean.TRUE.equals(req.getAttribute(TokenFilter.SCIM_ATTRIBUTE)) || !(req.getAttribute(Principal.ATTRIBUTE) instanceof Principal p)) {
            throw new PgScim.Refusal(403, null, "this needs a SCIM provisioner's access key");
        }
        return p.user();
    }

    private static JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            throw new PgScim.Refusal(400, "invalidSyntax", "a JSON body is required");
        }
        try {
            JsonNode n = JSON.readTree(body);
            if (n == null || !n.isObject()) {
                throw new PgScim.Refusal(400, "invalidSyntax", "the body is a JSON object");
            }
            return n;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new PgScim.Refusal(400, "invalidSyntax", "the body is not valid JSON");
        }
    }

    private static List<JsonNode> operations(JsonNode in) {
        JsonNode schemas = in.get("schemas");
        if (schemas == null || !schemas.isArray() || !java.util.stream.StreamSupport.stream(schemas.spliterator(), false).anyMatch(s -> PATCH_URN.equals(s.asText()))) {
            throw new PgScim.Refusal(400, "invalidSyntax", "a PATCH names the PatchOp schema");
        }
        JsonNode ops = in.get("Operations");
        if (ops == null || !ops.isArray() || ops.isEmpty() || ops.size() > 100) {
            throw new PgScim.Refusal(400, "invalidSyntax", "Operations is a list of 1 to 100");
        }
        List<JsonNode> out = new ArrayList<>();
        ops.forEach(out::add);
        return out;
    }

    private static String opKind(JsonNode op) {
        String k = op.path("op").asText("").toLowerCase(Locale.ROOT);
        if (!k.equals("add") && !k.equals("replace") && !k.equals("remove")) {
            throw new PgScim.Refusal(400, "invalidSyntax", "op is add, replace or remove");
        }
        return k;
    }

    /** Entra sends booleans as the strings "True" and "False"; anything else is refused. */
    static boolean bool(JsonNode v) {
        if (v != null && v.isBoolean()) {
            return v.asBoolean();
        }
        if (v != null && v.isTextual()) {
            String s = v.asText().strip().toLowerCase(Locale.ROOT);
            if (s.equals("true") || s.equals("false")) {
                return s.equals("true");
            }
        }
        throw new PgScim.Refusal(400, "invalidValue", "active is true or false");
    }

    private static String string(JsonNode v, boolean remove, String name, boolean nullable) {
        if (remove || v == null || v.isNull()) {
            if (nullable) {
                return null;
            }
            throw new PgScim.Refusal(400, "invalidValue", name + " cannot be empty");
        }
        if (!v.isTextual()) {
            throw new PgScim.Refusal(400, "invalidValue", name + " is a string");
        }
        return v.asText();
    }

    private static String optText(JsonNode in, String field) {
        JsonNode v = in.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            throw new PgScim.Refusal(400, "invalidValue", field + " is a string");
        }
        return v.asText();
    }

    private static int number(String v, int dflt, int min, int max) {
        if (v == null || v.isBlank()) {
            return dflt;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.strip())));
        } catch (NumberFormatException e) {
            throw new PgScim.Refusal(400, "invalidValue", "a number is expected");
        }
    }

    private static String unescape(String raw) {
        try {
            return JSON.readValue("\"" + raw + "\"", String.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new PgScim.Refusal(400, "invalidFilter", "a value is not a valid string");
        }
    }

    /** {@code attr eq "value"} joined by {@code and}; any other form is refused rather than guessed. */
    static Map<String, String> parseFilter(String filter) {
        Map<String, String> out = new LinkedHashMap<>();
        if (filter == null || filter.isBlank()) {
            return out;
        }
        if (filter.length() > 1000) {
            throw new PgScim.Refusal(400, "invalidFilter", "the filter is too long");
        }
        Matcher m = Pattern.compile("\\s*([A-Za-z][A-Za-z0-9.]*)\\s+eq\\s+\"((?:[^\"\\\\]|\\\\.)*)\"\\s*", Pattern.CASE_INSENSITIVE).matcher(filter);
        int at = 0;
        while (at < filter.length()) {
            m.region(at, filter.length());
            if (!m.lookingAt()) {
                throw new PgScim.Refusal(400, "invalidFilter", "only: attribute eq \"value\" [and ...] is supported");
            }
            String attr = switch (m.group(1).toLowerCase(Locale.ROOT)) {
                case "id" -> "id";
                case "externalid" -> "externalId";
                case "username" -> "userName";
                case "displayname" -> "displayName";
                default -> throw new PgScim.Refusal(400, "invalidFilter", "cannot filter on " + m.group(1));
            };
            String value = unescape(m.group(2));
            if (value.length() > 256 || out.put(attr, value) != null) {
                throw new PgScim.Refusal(400, "invalidFilter", "a value is too long, or an attribute is named twice");
            }
            at = m.end();
            if (at < filter.length()) {
                Matcher and = Pattern.compile("(?i)and\\s").matcher(filter);
                if (!and.region(at, filter.length()).lookingAt()) {
                    throw new PgScim.Refusal(400, "invalidFilter", "only and is supported");
                }
                at = and.end();
                if (filter.substring(at).isBlank()) {
                    throw new PgScim.Refusal(400, "invalidFilter", "the filter ends after and");
                }
            }
        }
        return out;
    }

    private static ObjectNode list(ArrayNode items, long total, int start) {
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add(LIST_URN);
        o.put("totalResults", total).put("startIndex", start).put("itemsPerPage", items.size());
        o.set("Resources", items);
        return o;
    }

    private static String location(HttpServletRequest req, String tail) {
        String port = (req.getScheme().equals("http") && req.getServerPort() == 80) || (req.getScheme().equals("https") && req.getServerPort() == 443)
                ? "" : ":" + req.getServerPort();
        return req.getScheme() + "://" + req.getServerName() + port + req.getContextPath() + BASE + tail;
    }

    private static ResponseEntity<String> ok(JsonNode body) {
        return ResponseEntity.ok().contentType(SCIM).body(body.toString());
    }

    // ---------------------------------------------------------------------------------------------------------------------------- errors

    @ExceptionHandler(PgScim.Refusal.class)
    ResponseEntity<String> refused(PgScim.Refusal e) {
        return error(e.status(), e.scimType(), e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<String> failed(Exception e) {
        if (e instanceof org.springframework.web.HttpRequestMethodNotSupportedException) {
            return error(405, null, "that method is not supported here");
        }
        if (e instanceof org.springframework.web.bind.MissingServletRequestParameterException || e instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) {
            return error(400, "invalidValue", "a parameter is missing or malformed");
        }
        return error(500, null, "the request could not be completed");
    }

    static ResponseEntity<String> error(int status, String scimType, String detail) {
        ObjectNode o = JSON.createObjectNode();
        o.putArray("schemas").add(ERROR_URN);
        o.put("status", Integer.toString(status));
        if (scimType != null) {
            o.put("scimType", scimType);
        }
        if (status == 409 && scimType == null) {
            o.put("scimType", "uniqueness");
        }
        o.put("detail", detail);
        return ResponseEntity.status(status).contentType(SCIM).body(o.toString());
    }
}
