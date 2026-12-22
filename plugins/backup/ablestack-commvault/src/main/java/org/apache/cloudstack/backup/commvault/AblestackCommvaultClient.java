// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.apache.cloudstack.backup.commvault;

import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.nio.TrustAllManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.apache.cloudstack.api.ApiErrorCode;
import org.apache.cloudstack.api.ServerApiException;
import org.apache.cloudstack.utils.security.SSLUtils;
import org.apache.cloudstack.backup.BackupOffering;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupVolumeService;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHeaders;
import org.apache.http.HttpResponse;
import org.apache.http.HttpStatus;
import org.apache.http.client.HttpClient;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.util.EntityUtils;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.HttpURLConnection;
import java.net.URISyntaxException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class AblestackCommvaultClient {
    private static final Logger LOG = LogManager.getLogger(AblestackCommvaultClient.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int HTTP_CONNECT_TIMEOUT_MS = 10000;
    private final URI apiURI;
    private final String apiName;
    private final String apiPassword;
    private final HttpClient httpClient;
    private final int requestTimeoutMillis;
    private final Object authenticationLock = new Object();
    private volatile String accessToken = null;
    private String cvtServerIp;
    private String cvtServerUsername;
    private String cvtServerPassword;
    private final int cvtServerPort = 22;

    public AblestackCommvaultClient(final String url, final String username, final String password, final boolean validateCertificate, final int timeout) throws URISyntaxException, NoSuchAlgorithmException, KeyManagementException {

        apiName = username;
        apiPassword = password;
        requestTimeoutMillis = timeout * 1000;

        this.apiURI = new URI(url);
        final RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(timeout * 1000)
                .setConnectionRequestTimeout(timeout * 1000)
                .setSocketTimeout(timeout * 1000)
                .build();

        if (!validateCertificate) {
            final SSLContext sslcontext = SSLUtils.getSSLContext();
            sslcontext.init(null, new X509TrustManager[]{new TrustAllManager()}, new SecureRandom());
            final SSLConnectionSocketFactory factory = new SSLConnectionSocketFactory(sslcontext, NoopHostnameVerifier.INSTANCE);
            this.httpClient = HttpClientBuilder.create()
                    .setDefaultRequestConfig(config)
                    .setSSLSocketFactory(factory)
                    .build();
        } else {
            this.httpClient = HttpClientBuilder.create()
                    .setDefaultRequestConfig(config)
                    .build();
        }

        authenticate(username, password);
        setCvtSshCredentials(this.apiURI.getHost(), username, password);
    }

    protected void setCvtSshCredentials(String hostIp, String username, String password) {
        this.cvtServerIp = hostIp;
        this.cvtServerUsername = username;
        this.cvtServerPassword = password;
    }

    private HttpJsonResponse executeJsonRequest(final String method, final String path, final JsonNode requestBody) throws IOException {
        return executeJsonRequest(method, path, requestBody, true);
    }

    private HttpJsonResponse executeJsonRequest(final String method, final String path, final JsonNode requestBody,
                                                final boolean authenticated) throws IOException {
        final String token = accessToken;
        HttpJsonResponse response = executeJsonRequestOnce(method, path, requestBody, authenticated ? token : null);
        if (authenticated && response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED) {
            reauthenticateIfTokenUnchanged(token);
            response = executeJsonRequestOnce(method, path, requestBody, accessToken);
            if (response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED) {
                throw unauthorizedException();
            }
        }
        return response;
    }

    private HttpJsonResponse executeJsonRequestOnce(final String method, final String path, final JsonNode requestBody,
                                                    final String token) throws IOException {
        HttpURLConnection connection = null;
        final String requestUrl = apiURI.toString() + path;
        try {
            final URL url = new URL(requestUrl);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            connection.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(requestTimeoutMillis);

            if (StringUtils.isNotBlank(token)) {
                connection.setRequestProperty("Authtoken", token);
            }

            if (requestBody != null) {
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                try (OutputStream os = connection.getOutputStream()) {
                    os.write(OBJECT_MAPPER.writeValueAsBytes(requestBody));
                }
            }

            final int responseCode = connection.getResponseCode();
            final String responseBody = readConnectionBody(connection, responseCode);
            LOG.trace("Response received in {} request. statusCode=[{}], URL=[{}].", method, responseCode, requestUrl);
            return new HttpJsonResponse(responseCode, responseBody);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private String readConnectionBody(final HttpURLConnection connection, final int responseCode) throws IOException {
        final java.io.InputStream inputStream = responseCode >= 200 && responseCode < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
        if (inputStream == null) {
            return "";
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            final StringBuilder response = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                response.append(line);
            }
            return response.toString();
        }
    }

    private static final class HttpJsonResponse {
        private final int statusCode;
        private final String body;

        private HttpJsonResponse(final int statusCode, final String body) {
            this.statusCode = statusCode;
            this.body = body;
        }

        private boolean isSuccessful() {
            return statusCode >= 200 && statusCode < 300;
        }
    }

    private void authenticate(final String username, final String password) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            requestBody.put("username", username);
            requestBody.put("password", Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));

            final HttpJsonResponse response = executeJsonRequest("POST", "/Login", requestBody, false);
            if (response.statusCode != HttpURLConnection.HTTP_OK) {
                throw new CloudRuntimeException("Failed to authenticate Commvault API client. HTTP status=" + response.statusCode
                        + ", responseBody=" + response.body);
            }

            final JsonNode root = OBJECT_MAPPER.readTree(response.body);
            final JsonNode tokenNode = root.get("token");
            if (tokenNode != null && !tokenNode.asText().isBlank()) {
                accessToken = tokenNode.asText();
                return;
            }

            throw new CloudRuntimeException("Commvault login succeeded but token was not returned.");
        } catch (final IOException e) {
            throw new CloudRuntimeException("Failed to authenticate Commvault API service due to: " + e.getMessage(), e);
        }
    }

    private void reauthenticateIfTokenUnchanged(final String failedToken) {
        synchronized (authenticationLock) {
            if (StringUtils.equals(failedToken, accessToken)) {
                authenticate(apiName, apiPassword);
            }
        }
    }

    private ServerApiException unauthorizedException() {
        return new ServerApiException(ApiErrorCode.UNAUTHORIZED,
                "Commvault API call unauthorized after re-authentication. Check username/password or contact your backup administrator.");
    }

    private void checkResponseOK(final HttpResponse response) {
        if (response.getStatusLine().getStatusCode() == HttpStatus.SC_NO_CONTENT) {
            LOG.debug("Requested Commvault resource does not exist");
            return;
        }
        if (!(response.getStatusLine().getStatusCode() == HttpStatus.SC_OK ||
                response.getStatusLine().getStatusCode() == HttpStatus.SC_ACCEPTED) &&
                response.getStatusLine().getStatusCode() != HttpStatus.SC_NO_CONTENT) {
            String responseBody = getResponseBody(response);
            LOG.debug(String.format("HTTP request failed, status code is [%s], response is: [%s], response body is: [%s].",
                    response.getStatusLine().getStatusCode(), response, responseBody));
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format(
                    "Got invalid API status code returned by the Commvault server. statusCode=%s, responseBody=%s",
                    response.getStatusLine().getStatusCode(), responseBody));
        }
    }

    private String getResponseBody(final HttpResponse response) {
        if (response == null || response.getEntity() == null) {
            return "";
        }
        try {
            return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOG.warn("Failed to read Commvault API response body", e);
            return "";
        }
    }

    private void checkResponseTimeOut(final Exception e) {
        if (e instanceof ConnectionPoolTimeoutException) {
            throw new ServerApiException(ApiErrorCode.RESOURCE_UNAVAILABLE_ERROR,
                    "Commvault API connection pool wait timed out. No connection was available; please retry the operation.");
        }
        if (e instanceof ConnectTimeoutException || e instanceof SocketTimeoutException) {
            throw new ServerApiException(ApiErrorCode.RESOURCE_UNAVAILABLE_ERROR, "Commvault API operation timed out, please try again.");
        }
    }

    private HttpResponse get(final String path) throws IOException {
        return executeAuthenticatedRequest("GET", path);
    }

    private HttpResponse delete(final String path) throws IOException {
        return executeAuthenticatedRequest("DELETE", path);
    }

    private HttpResponse executeAuthenticatedRequest(final String method, final String path) throws IOException {
        return executeAuthenticatedRequest(method, path, java.util.Map.of());
    }

    private HttpResponse executeAuthenticatedRequest(final String method, final String path,
            java.util.Map<String, String> headers) throws IOException {
        final String url = apiURI.toString() + path;
        for (int attempt = 0; attempt < 2; attempt++) {
            final String token = accessToken;
            final HttpRequestBase request = "GET".equals(method) ? new HttpGet(url) : new HttpDelete(url);
            if (StringUtils.isNotBlank(token)) {
                request.setHeader("Authtoken", token);
            }
            request.setHeader(HttpHeaders.ACCEPT, "application/json");
            headers.forEach(request::setHeader);
            // Callers may return without reading a DELETE body or an unavailable Client response.
            // The response handler releases the pooled connection on success and every exception path.
            final HttpResponse response = httpClient.execute(request, received -> {
                final HttpResponse buffered = new BasicHttpResponse(received.getStatusLine());
                buffered.setHeaders(received.getAllHeaders());
                if (received.getEntity() != null) {
                    final ByteArrayEntity entity = new ByteArrayEntity(EntityUtils.toByteArray(received.getEntity()));
                    entity.setContentType(received.getEntity().getContentType());
                    entity.setContentEncoding(received.getEntity().getContentEncoding());
                    buffered.setEntity(entity);
                }
                return buffered;
            });
            if (response.getStatusLine().getStatusCode() == HttpStatus.SC_UNAUTHORIZED) {
                if (attempt == 0) {
                    reauthenticateIfTokenUnchanged(token);
                    continue;
                }
                throw unauthorizedException();
            }
            LOG.trace("Response received in {} request. statusCode=[{}], URL=[{}].",
                    method, response.getStatusLine().getStatusCode(), url);
            return response;
        }
        throw unauthorizedException();
    }

    // GET https://<commserveIp>/commandcenter/api/Client
    // client에 호스트가 연결되어있는지 확인하는 API로 호스트가 없는 경우 null, 있는 경우 clientId 반환
    public String getClientId(String hostName) {
        if (StringUtils.isBlank(hostName)) {
            return null;
        }

        try {
            final HttpResponse response = get("/Client");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode clientProperties = root.path("clientProperties");
            if (!clientProperties.isArray()) {
                return null;
            }

            for (JsonNode clientProperty : clientProperties) {
                JsonNode clientEntity = clientProperty.path("client").path("clientEntity");
                String clientName = clientEntity.path("clientName").asText(null);
                String clientId = clientEntity.path("clientId").asText(null);

                if (StringUtils.equalsIgnoreCase(hostName, clientName)
                        && StringUtils.isNotBlank(clientId)
                        && isClientEntityAvailable(clientId)) {
                    return clientId;
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getClientId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // Retire된 Client가 /Client 목록에는 남아 있어도 /Client/<clientId> 상세 조회에서는
    // errorCode=4로 반환될 수 있으므로 실제로 유효한 Client entity인지 확인한다.
    private boolean isClientEntityAvailable(String clientId) {
        if (StringUtils.isBlank(clientId)) {
            return false;
        }

        try {
            final HttpResponse response = get("/Client/" + clientId);
            if (response.getStatusLine().getStatusCode() != HttpStatus.SC_OK || response.getEntity() == null) {
                return false;
            }

            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);

            if (root.path("errorCode").asInt(0) != 0) {
                return false;
            }

            JsonNode clientProperties = root.path("clientProperties");
            return clientProperties.isArray() && !clientProperties.isEmpty();
        } catch (final IOException e) {
            LOG.error("Failed to validate Commvault client entity [{}]: ", clientId, e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Plan
    // plan 조회하는 API로 없는 경우 빈 배열, 있는 경우 plan 명, plan id 반환
    public List<BackupOffering> listPlans() {
        final List<BackupOffering> offerings = new ArrayList<>();
        try {
            final HttpResponse response = get("/Plan");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode plans = root.path("plans");
            if (plans.isArray()) {
                for (JsonNode planNode : plans) {
                    JsonNode planDetails = planNode.path("plan");
                    if (!planDetails.isMissingNode()) {
                        String planId = planDetails.path("planId").asText();
                        String planName = planDetails.path("planName").asText();
                        offerings.add(new AblestackCommvaultBackupOffering(planName, planId));
                    }
                }
            }
            return offerings;
        } catch (final IOException e) {
            LOG.error("Failed to request listPlans commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return offerings;
    }

    // GET https://<commserveIp>/commandcenter/api/v2/Plan/<planId>
    // plan 상세 조회하는 API로 없는 경우 null, type이 deleteRpo인 경우 값이 있는 경우 schedule task id 반환, type이 updateRpo인 경우 plan 반환
    public String getScheduleTaskId(String type, String planId) {
        try {
            final HttpResponse response = get("/v2/Plan/" + planId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode planNode = root.path("plan");
            if (type.equals("deleteRpo")) {
                JsonNode scheduleTaskIdNode = planNode.path("schedule").path("task").path("taskId");
                if (!scheduleTaskIdNode.isMissingNode()) {
                    return scheduleTaskIdNode.asText();
                }
            } else {
                JsonNode plan = planNode.path("summary").path("plan");
                return plan.toString();
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getScheduleTaskId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // GET https://<commserveIp>/commandcenter/api/schedulepolicy/<taskId>
    // 스케줄 정책 조회하는 API로 없는 경우 null, 있는 경우 subtaskid 반환
    public String getSubTaskId(String taskId) {
        try {
            final HttpResponse response = get("/schedulepolicy/" + taskId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode subTaskIdNode = root.path("taskInfo").path("subTasks");
            if (!subTaskIdNode.isArray() || subTaskIdNode.isEmpty()) {
                return null;
            }
            return subTaskIdNode.get(0).path("subTask").path("subTaskId").asText(null);
        } catch (final IOException e) {
            LOG.error("Failed to request getSubTaskId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // DELETE https://<commserveIp>/commandcenter/api/schedulepolicy/<taskId>/schedule/<subTaskId>
    // 스케줄 정책 조회하여 스케줄 삭제
    public Boolean deleteSchedulePolicy(String taskId, String subTaskId) {
        try {
            final HttpResponse response = delete("/schedulepolicy/" + taskId + "/schedule/" + subTaskId);
            checkResponseOK(response);
            return true;
        } catch (final IOException e) {
            LOG.error("Failed to request deleteSchedulePolicy commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/V2/StoragePolicy
    // storagePolicy 조회하는 API로 없는 경우 null, 있는 경우 storagePolicyId 반환
    public String getStoragePolicyId(String planName) {
        try {
            final HttpResponse response = get("/V2/StoragePolicy");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode policies = root.path("policies");
            if (policies.isArray()) {
                for (JsonNode policy : policies) {
                    JsonNode storagePolicy = policy.path("storagePolicy");
                    JsonNode storagePolicyName = storagePolicy.path("storagePolicyName");
                    JsonNode storagePolicyId = storagePolicy.path("storagePolicyId");
                    if (!storagePolicyId.isMissingNode() && planName.equals(storagePolicyName.asText())) {
                        return storagePolicyId.asText();
                    }
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getStoragePolicyId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    /** Verify the complete destination list before importing a Plan or changing its configuration. */
    public void validatePlanBackupDestinations(String planId) {
        final String validationError = "Unable to verify the Commvault Plan backup destinations. "
                + "The backup offering was not imported. Check the Plan configuration and try again.";
        try {
            final HttpResponse response = get("/V4/ServerPlan/" + planId);
            checkResponseOK(response);
            if (response.getEntity() == null) {
                throw new CloudRuntimeException(validationError);
            }
            final JsonNode root = OBJECT_MAPPER.readTree(EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
            if (root == null || !root.isObject() || root.path("errorCode").asInt(0) != 0) {
                throw new CloudRuntimeException(validationError);
            }
            final JsonNode primaryIds = root.path("backupDestinationIds");
            final JsonNode destinations = root.path("backupDestinations");
            if (!primaryIds.isArray() || primaryIds.isEmpty() || !destinations.isArray() || destinations.isEmpty()) {
                throw new CloudRuntimeException(validationError);
            }
            final Set<String> primaryDestinationIds = new HashSet<>();
            for (JsonNode id : primaryIds) {
                if (!id.asText().matches("[1-9][0-9]*")) {
                    throw new CloudRuntimeException(validationError);
                }
                primaryDestinationIds.add(id.asText());
            }
            final Set<String> listedDestinationIds = new HashSet<>();
            boolean hasSecondaryDestination = false;
            for (JsonNode destination : destinations) {
                final String id = destination.path("planBackupDestination").path("id").asText();
                if (!id.matches("[1-9][0-9]*")) {
                    throw new CloudRuntimeException(validationError);
                }
                listedDestinationIds.add(id);
                // Commvault also lists the source snapshot copy separately from the primary disk destination.
                final boolean primarySnapshot = destination.path("isSnapCopy").asBoolean(false)
                        && "SNAPSHOT_PRIMARY".equals(destination.path("copyTypeName").asText());
                if (!primaryDestinationIds.contains(id) && !primarySnapshot) {
                    hasSecondaryDestination = true;
                }
            }
            if (!listedDestinationIds.containsAll(primaryDestinationIds)) {
                throw new CloudRuntimeException(validationError);
            }
            if (hasSecondaryDestination) {
                throw new CloudRuntimeException("The Commvault Plan cannot be imported because it has a secondary backup destination "
                        + "(Secondary Copy / Auxiliary Copy), which is not supported. "
                        + "Select a Plan configured with primary backup destinations only.");
            }
        } catch (final IOException e) {
            LOG.warn("Failed to verify backup destinations for Commvault Plan [{}].", planId, e);
            checkResponseTimeOut(e);
            throw new CloudRuntimeException(validationError, e);
        }
    }

    // GET https://<commserveIp>/commandcenter/api/backupset?clientName=<hostName>
    // 호스트의 default backupset 조회하는 API로 없는 경우 null, 있는 경우 backupsetId 반환
    public String getDefaultBackupSetId(String hostName) {
        try {
            final HttpResponse response = get("/Backupset?clientName=" + hostName);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode backupsetProperties = root.path("backupsetProperties");
            if (!backupsetProperties.isArray() || backupsetProperties.isEmpty()) {
                return null;
            }
            for (JsonNode backupsetProperty : backupsetProperties) {
                JsonNode backupSetEntity = backupsetProperty.path("backupSetEntity");
                String backupsetName = backupSetEntity.path("backupsetName").asText();
                String applicationId = backupSetEntity.path("applicationId").asText();
                if ("defaultBackupSet".equalsIgnoreCase(backupsetName) && "29".equals(applicationId)) {
                    String backupsetId = backupSetEntity.path("backupsetId").asText();
                    if (StringUtils.isNotBlank(backupsetId)) {
                        return backupsetId;
                    }
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getDefaultBackupSetId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/Backupset/<backupsetId>
    // 호스트의 BackupSet에 백업 경로와 Plan을 설정하는 API로 성공한 경우 true, 실패한 경우 false 반환
    public boolean setBackupSet(String path, String planType, String planName, String planSubtype, String planId, String companyId, String backupSetId) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode backupsetProperties = requestBody.putObject("backupsetProperties");

            final ObjectNode subClient = backupsetProperties.putArray("subClientList").addObject();
            subClient.putArray("content").addObject().put("path", path);
            subClient.put("contentOperationType", "OVERWRITE");
            final ObjectNode fsSubClientProp = subClient.putObject("fsSubClientProp");
            fsSubClientProp.put("useGlobalFilters", "USE_CELL_LEVEL_POLICY");
            fsSubClientProp.put("oneTouchSubclient", false);

            final ObjectNode planEntity = backupsetProperties.putObject("planEntity");
            planEntity.put("planId", Integer.parseInt(planId));
            planEntity.put("planName", planName);
            planEntity.put("planType", Integer.parseInt(planType));
            planEntity.put("planSubtype", Integer.parseInt(planSubtype));
            planEntity.putObject("entityInfo").put("companyId", Integer.parseInt(companyId));
            backupsetProperties.put("useContentFromPlan", false);

            final HttpJsonResponse response = executeJsonRequest("POST", "/Backupset/" + backupSetId, requestBody);
            if (!response.isSuccessful()) {
                return false;
            }

            final JsonNode responseArray = OBJECT_MAPPER.readTree(response.body).path("response");
            return responseArray.isArray() && !responseArray.isEmpty()
                    && responseArray.get(0).path("errorCode").asInt(-1) == 0;
        } catch (final IOException e) {
            LOG.error("Failed to request setBackupSet commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Client/<clientId>
    // client의 File System applicationId를 조회하는 API로 없는 경우 null, 있는 경우 applicationId 반환
    public String getApplicationId(String clientId) {
        try {
            final HttpResponse response = get("/Client/" + clientId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode clientProperties = root.path("clientProperties");
            if (!clientProperties.isArray() || clientProperties.isEmpty()) {
                return null;
            }
            for (JsonNode clientProp : clientProperties) {
                JsonNode idaList = clientProp.path("client").path("idaList");
                if (!idaList.isArray() || idaList.isEmpty()) {
                    continue;
                }
                for (JsonNode idaItem : idaList) {
                    JsonNode idaEntity = idaItem.path("idaEntity");
                    String applicationId = idaEntity.path("applicationId").asText();
                    if ("29".equals(applicationId)) {
                        return applicationId;
                    }
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getApplicationId commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // GET https://<commserveIp>/commandcenter/api/Client/<clientId>
    // client의 설치 및 준비상태를 조회하는 API로 정상인 경우 true, 정상 상태가 아닌 경우 readiness check 수행
    public boolean getClientProps(String clientId) {
        try {
            final HttpResponse response = get("/Client/" + clientId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode clientProperties = root.path("clientProperties");
            if (!clientProperties.isArray() || clientProperties.isEmpty()) {
                return false;
            }
            for (JsonNode clientProp : clientProperties) {
                JsonNode clientReadiness = clientProp.path("clientReadiness");
                if (clientReadiness.isMissingNode() || clientReadiness.isNull()) {
                    continue;
                }
                String readinessStatus = normalizeReadinessText(clientReadiness.path("readinessStatus").asText(null));
                if ("Ready.".equalsIgnoreCase(readinessStatus)) {
                    return true;
                }
                return getClientCheckReadiness(clientId);
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getClientProps commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Client/<clientId>/CheckReadiness?network=true&resourceCapacity=true&includeDisabledClients=false&NeedXmlResp=true&ApplicationReadinessOption=1
    // client 준비상태를 체크하는 API로 모든 readiness 상태가 정상인 경우 true 반환
    public boolean getClientCheckReadiness(String clientId) {
        try {
            final HttpResponse response = get("/Client/" + clientId + "/CheckReadiness?network=true&resourceCapacity=true&includeDisabledClients=false&NeedXmlResp=true&ApplicationReadinessOption=1");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode summary = root.path("summary");
            if (!summary.isArray() || summary.isEmpty()) {
                return false;
            }
            for (JsonNode entity : summary) {
                JsonNode statusNode = entity.path("status");
                JsonNode entityStatusNode = entity.path("entityStatus");
                if (statusNode.isMissingNode() || statusNode.isNull() || entityStatusNode.isMissingNode() || entityStatusNode.isNull()) {
                    return false;
                }
                String status = normalizeReadinessText(statusNode.asText(null));
                if (entityStatusNode.asInt(-1) != 0 || !"Ready.".equalsIgnoreCase(status)) {
                    return false;
                }
            }
            return true;
        } catch (final IOException e) {
            LOG.error("Failed to request getClientCheckReadiness commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Client/<clientId>/CheckReadiness?network=true&resourceCapacity=true&includeDisabledClients=false&NeedXmlResp=true&ApplicationReadinessOption=1
    // client 준비상태의 상세 정보를 조회하는 API로 Client, MediaAgent 등의 role별 status와 reason 반환
    public String getClientCheckReadinessDetails(String clientId) {
        try {
            final HttpResponse response = get("/Client/" + clientId + "/CheckReadiness?network=true&resourceCapacity=true&includeDisabledClients=false&NeedXmlResp=true&ApplicationReadinessOption=1");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            return extractClientReadinessDetails(root);
        } catch (final IOException e) {
            LOG.error("Failed to request getClientCheckReadinessDetails commvault api due to : ", e);
            checkResponseTimeOut(e);
            return "Unable to read Commvault client readiness details: " + e.getMessage();
        }
    }

    private String extractClientReadinessDetails(JsonNode root) {
        JsonNode summary = root.path("summary");
        if (!summary.isArray() || summary.isEmpty()) {
            return "status=[unknown], reason=[unknown]";
        }
        List<String> details = new ArrayList<>();
        for (JsonNode entity : summary) {
            String role = entity.path("entity").path("entityName").asText("unknown");
            String status = normalizeReadinessText(entity.path("status").asText("unknown"));
            String reason = normalizeReadinessText(entity.path("reason").asText(""));
            if (StringUtils.isBlank(reason)) {
                reason = getReadinessReason(root);
            }
            if ("Ready.".equalsIgnoreCase(reason)) {
                reason = "none";
            }
            details.add(String.format("role=[%s], status=[%s], reason=[%s]",
                    StringUtils.defaultIfBlank(role, "unknown"),
                    StringUtils.defaultIfBlank(status, "unknown"),
                    StringUtils.defaultIfBlank(reason, "unknown")));
        }
        return String.join("; ", details);
    }

    private String getReadinessReason(JsonNode root) {
        JsonNode detail = root.path("detail");
        if (!detail.isArray() || detail.isEmpty()) {
            return "unknown";
        }
        List<String> reasons = new ArrayList<>();
        for (JsonNode item : detail) {
            String status = normalizeReadinessText(item.path("ReadinessStatus").asText(null));
            String subclient = item.path("Subclient").path("entityName").asText(null);
            if (StringUtils.isBlank(status)) {
                continue;
            }
            if (!StringUtils.equalsIgnoreCase(status, "Ready.")) {
                reasons.add(String.format("subclient=[%s], readinessStatus=[%s]",
                        StringUtils.defaultIfBlank(subclient, "unknown"),
                        status));
            }
        }
        if (!reasons.isEmpty()) {
            return String.join("; ", reasons);
        }
        return "Ready.";
    }

    private String normalizeReadinessText(String value) {
        return StringUtils.trimToEmpty(value).replaceAll("\\s+", " ");
    }

    // GET https://<commserveIp>/commandcenter/api/V4/ServerPlan/<planId>
    // plan 상세 조회하는 API로 없는 경우 null, 있는 경우 planName 반환
    public String getPlanName(String planId) {
        try {
            final HttpResponse response = get("/V4/ServerPlan/" + planId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode planName = root.path("plan").path("name");
            if (planName.isMissingNode() || planName.isNull() || planName.asText().isEmpty()) {
                return null;
            }
            return planName.asText();
        } catch (final IOException e) {
            LOG.error("Failed to request plan detail commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/Backupset
    // 가상머신에 백업 오퍼링 할당 시 backupset 생성하는 API
    public boolean createBackupSet(String vmName, String applicationId, String clientId, String planId) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode backupSetInfo = requestBody.putObject("backupSetInfo");
            final ObjectNode backupSetEntity = backupSetInfo.putObject("backupSetEntity");
            backupSetEntity.put("backupsetName", vmName);
            backupSetEntity.put("applicationId", Integer.parseInt(applicationId));
            backupSetEntity.put("clientId", Integer.parseInt(clientId));

            final ObjectNode subClient = backupSetInfo.putArray("subClientList").addObject();
            subClient.putArray("content").addObject().put("path", "/");
            subClient.put("contentOperationType", "OVERWRITE");
            final ObjectNode fsSubClientProp = subClient.putObject("fsSubClientProp");
            fsSubClientProp.put("useGlobalFilters", "USE_CELL_LEVEL_POLICY");
            fsSubClientProp.put("oneTouchSubclient", false);
            subClient.put("useLocalArchivalRules", false);

            backupSetInfo.putObject("commonBackupSet").put("isDefaultBackupSet", false);
            backupSetInfo.putObject("planEntity").put("planId", Integer.parseInt(planId));
            backupSetInfo.put("useContentFromPlan", false);

            final HttpJsonResponse response = executeJsonRequest("POST", "/Backupset", requestBody);
            if (!response.isSuccessful()) {
                return false;
            }

            final JsonNode responseArray = OBJECT_MAPPER.readTree(response.body).path("response");
            return responseArray.isArray() && !responseArray.isEmpty()
                    && responseArray.get(0).path("errorCode").asInt(-1) == 0;
        } catch (final IOException e) {
            LOG.error("Failed to request createBackupSet commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    /** 기존 백업본과 하위 클라이언트의 백업 경로를 유지하면서 VM BackupSet을 재사용한다. */
    public boolean ensureVmBackupSet(String hostName, String vmName, String planId) {
        return prepareVmBackupSet(hostName, vmName, planId) != null;
    }

    // 생성 또는 재사용한 BackupSet ID를 반환하여 Mold가 관리 대상을 기록할 수 있도록 한다.
    public String prepareVmBackupSet(String hostName, String vmName, String planId) {
        if (StringUtils.isAnyBlank(hostName, vmName, planId) || !planId.matches("[1-9][0-9]*")) {
            throw new CloudRuntimeException("Commvault host, VM and a valid Plan ID are required");
        }
        final JsonNode properties = getVmBackupSetProperties(hostName, vmName);
        if (properties != null) {
            validateVmBackupSetPlan(hostName, properties, planId);
            return properties.path("backupSetEntity").path("backupsetId").asText();
        }
        final String clientId = getClientId(hostName);
        final String applicationId = StringUtils.isNotBlank(clientId) ? getApplicationId(clientId) : null;
        if (!"29".equals(applicationId) || !createBackupSet(vmName, applicationId, clientId, planId)) {
            return null;
        }
        final JsonNode confirmed = getVmBackupSetProperties(hostName, vmName);
        if (confirmed == null) { return null; }
        validateVmBackupSetPlan(hostName, confirmed, planId);
        return confirmed.path("backupSetEntity").path("backupsetId").asText();
    }

    private void validateVmBackupSetPlan(String hostName, JsonNode properties, String expectedPlanId) {
        final String actualPlanId = getVmBackupSetPlanId(hostName, properties);
        final JsonNode entity = properties.path("backupSetEntity");
        final String identity = String.format("host=[%s], vm=[%s], backupSetId=[%s]", hostName,
                entity.path("backupsetName").asText(), entity.path("backupsetId").asText());
        if (StringUtils.isBlank(actualPlanId)) {
            throw new CloudRuntimeException("Unable to confirm the Commvault VM BackupSet Plan; " + identity);
        }
        if (!expectedPlanId.equals(actualPlanId)) {
            throw new CloudRuntimeException("The existing Commvault VM BackupSet Plan does not match the Mold backup offering; "
                    + identity + ", expectedPlanId=[" + expectedPlanId + "], actualPlanId=[" + actualPlanId + "]. Verify the external configuration.");
        }
    }

    // 목록의 planEntity는 비어 있을 수 있으므로, 이 경우 BackupSet ID로 상세 Plan을 확인한다.
    // GET /Backupset/{backupsetId}: 목록·Subclient 응답의 Plan 생략을 실제 Plan 불일치로 판단하지 않는다.
    private String getVmBackupSetPlanId(String hostName, JsonNode properties) {
        final String listedPlanId = properties.path("planEntity").path("planId").asText();
        if (listedPlanId.matches("[1-9][0-9]*")) { return listedPlanId; }

        final JsonNode expectedEntity = properties.path("backupSetEntity");
        final String backupSetId = expectedEntity.path("backupsetId").asText();
        final JsonNode details = getBackupSetProperties(hostName, "/Backupset/" + backupSetId);
        if (details.size() != 1) {
            throw new CloudRuntimeException("Commvault BackupSet detail identity could not be confirmed: " + backupSetId);
        }
        final JsonNode detailed = details.get(0);
        final JsonNode actualEntity = detailed.path("backupSetEntity");
        for (String field : List.of("backupsetId", "backupsetName", "applicationId", "clientId", "instanceId")) {
            if (expectedEntity.hasNonNull(field) && !expectedEntity.path(field).asText().equals(actualEntity.path(field).asText())) {
                throw new CloudRuntimeException("Commvault BackupSet detail identity does not match the selected BackupSet: " + backupSetId);
            }
        }
        final String detailedPlanId = detailed.path("planEntity").path("planId").asText();
        return detailedPlanId.matches("[1-9][0-9]*") ? detailedPlanId : "";
    }

    private JsonNode getVmBackupSetProperties(String hostName, String vmName) {
        JsonNode matched = null;
        for (JsonNode item : getBackupSetProperties(hostName)) {
            final JsonNode entity = item.path("backupSetEntity");
            if (vmName.equals(entity.path("backupsetName").asText()) && "29".equals(entity.path("applicationId").asText())) {
                if (matched != null) {
                    throw new CloudRuntimeException("Commvault VM BackupSet identity is ambiguous");
                }
                matched = item;
            }
        }
        return matched;
    }

    // 조회 실패나 응답 오류를 BackupSet이 없는 경우로 판단하지 않는다.
    private JsonNode getBackupSetProperties(String hostName) {
        return getBackupSetProperties(hostName, "/Backupset?clientName=" + java.net.URLEncoder.encode(hostName, StandardCharsets.UTF_8));
    }

    private JsonNode getBackupSetProperties(String hostName, String path) {
        try {
            final HttpResponse response = get(path);
            checkResponseOK(response);
            if (response.getEntity() == null) {
                throw new CloudRuntimeException("Commvault BackupSet inventory is empty");
            }
            final JsonNode root = OBJECT_MAPPER.readTree(EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) {
                throw new CloudRuntimeException("Commvault BackupSet inventory is invalid");
            }
            final JsonNode backupSets = root.path("backupsetProperties");
            if (!backupSets.isArray() || root.path("errorCode").asInt(0) != 0) {
                throw new CloudRuntimeException("Commvault BackupSet inventory could not be confirmed");
            }
            for (JsonNode item : backupSets) {
                final JsonNode entity = item.path("backupSetEntity");
                if (!entity.isObject() || StringUtils.isBlank(entity.path("backupsetName").asText())
                        || !entity.path("applicationId").asText().matches("[1-9][0-9]*")
                        || !entity.path("backupsetId").asText().matches("[1-9][0-9]*")
                        || (entity.hasNonNull("clientName") && !hostName.equalsIgnoreCase(entity.path("clientName").asText()))) {
                    throw new CloudRuntimeException("Commvault BackupSet inventory contains an invalid entity");
                }
            }
            return backupSets;
        } catch (final IOException e) {
            checkResponseTimeOut(e);
            throw new CloudRuntimeException("Unable to confirm the Commvault VM BackupSet", e);
        }
    }

    // 호스트에 등록된 File System BackupSet의 이름, ID, Plan 정보를 조회한다.
    public List<VmBackupSet> listVmBackupSets(String hostName) {
        final List<VmBackupSet> result = new java.util.ArrayList<>();
        final java.util.Set<String> names = new java.util.HashSet<>();
        for (JsonNode item : getBackupSetProperties(hostName)) {
            final JsonNode entity = item.path("backupSetEntity");
            if (!"29".equals(entity.path("applicationId").asText())) { continue; }
            final String vmName = entity.path("backupsetName").asText();
            if (!names.add(vmName)) {
                throw new CloudRuntimeException("Commvault VM BackupSet identity is ambiguous");
            }
            result.add(new VmBackupSet(hostName, vmName, entity.path("backupsetId").asText(),
                    "defaultBackupSet".equalsIgnoreCase(vmName) ? "" : getVmBackupSetPlanId(hostName, item)));
        }
        return result;
    }

    // 삭제 직전 관리 대상의 ID와 Plan을 재확인하고, 삭제 후 조회에서도 사라졌는지 확인한다.
    public boolean deleteVmBackupSet(VmBackupSet expected) {
        if (expected == null || StringUtils.isAnyBlank(expected.hostName, expected.vmName, expected.backupSetId, expected.planId)
                || "defaultBackupSet".equalsIgnoreCase(expected.vmName)) {
            throw new CloudRuntimeException("An exact managed VM BackupSet reference is required for deletion");
        }
        final JsonNode current = getVmBackupSetProperties(expected.hostName, expected.vmName);
        if (current == null) { return true; }
        if (!expected.backupSetId.equals(current.path("backupSetEntity").path("backupsetId").asText())) {
            throw new CloudRuntimeException("The Commvault BackupSet identity changed during offering deletion");
        }
        validateVmBackupSetPlan(expected.hostName, current, expected.planId);
        return deleteBackupSet(expected.backupSetId) && getVmBackupSetProperties(expected.hostName, expected.vmName) == null;
    }

    public static class VmBackupSet {
        public String hostName;
        public String vmName;
        public String backupSetId;
        public String planId;

        public VmBackupSet(String hostName, String vmName, String backupSetId, String planId) {
            this.hostName = hostName;
            this.vmName = vmName;
            this.backupSetId = backupSetId;
            this.planId = planId;
        }
    }

    // DELETE https://<commserveIp>/commandcenter/api/Backupset/<backupSetId>
    // BackupSet을 명시적으로 삭제하는 API. 백업 오퍼링 연결 해제 시에는 BackupSet을 유지한다.
    // Commvault 11.44 환경에서는 Delete Backup Set MPA(다중 사용자 승인) 정책 적용 여부를 확인해야 한다.
    // ABLESTACK이 관리하는 Commvault Client는 Delete Backup Set MPA 승인 대상 Client Group에서 제외해야 자동 BackupSet 삭제가 정상 동작한다.
    // 승인 대기나 HTTP 성공 응답만으로 삭제 완료를 판단하지 않으며, deleteVmBackupSet에서 재조회하여 실제 삭제를 확인한다.
    // 참고: https://docs.commvault.com/v11/software/authorization_operations_associated_with_get_and_process_authorization.html
    public boolean deleteBackupSet(String backupSetId) {
        try {
            final HttpResponse response = delete("/Backupset/" + backupSetId);
            checkResponseOK(response);
            return true;
        } catch (final ServerApiException e) {
            LOG.error("Failed to delete Commvault backupSet [{}]: {}", backupSetId, e.getMessage(), e);
            throw e;
        } catch (final IOException e) {
            LOG.error("Failed to request deleteBackupSet commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Subclient?clientId=<clientId>
    // VM BackupSet에 연결된 File System Subclient를 조회하는 API로 없는 경우 null, 있는 경우 subClientEntity 반환
    public String getSubclient(String clientId, String vmName) {
        try {
            final HttpResponse response = get("/Subclient?clientId=" + clientId);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode subClients = root.path("subClientProperties");
            if (!subClients.isArray() || subClients.isEmpty()) {
                return null;
            }
            for (JsonNode item : subClients) {
                JsonNode entity = item.path("subClientEntity");
                String backupsetName = entity.path("backupsetName").asText();
                String applicationId = entity.path("applicationId").asText();
                if (vmName.equals(backupsetName) && "29".equals(applicationId)) {
                    return entity.toString();
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getSubclient commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/Subclient/<subclientId>
    // 호스트의 backupset 콘텐츠 경로를 변경하는 API로 없는 경우 null, 있는 경우 backupsetId 반환
    public boolean updateBackupSet(String path, String subclientId, String clientId, String applicationId, String backupsetId, String instanceId, String subclientName, String backupsetName) {
        final ArrayNode content = buildPathsJson(path);
        if (content.isEmpty()) {
            return false;
        }

        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode subClientProperties = requestBody.putObject("subClientProperties");
            subClientProperties.putObject("commonProperties")
                    .putObject("impersonateUserCredentialinfo")
                    .put("credentialId", 0);
            subClientProperties.set("content", content);

            final ObjectNode fsSubClientProp = subClientProperties.putObject("fsSubClientProp");
            fsSubClientProp.put("includePolicyFilters", false);
            fsSubClientProp.put("useGlobalFilters", "USE_CELL_LEVEL_POLICY");
            fsSubClientProp.put("backupSystemState", false);
            fsSubClientProp.put("oneTouchSubclient", false);
            fsSubClientProp.put("followMountPointsMode", "FOLLOW_MOUNT_POINTS_ON");
            fsSubClientProp.put("customSubclientContentFlags", 0);
            fsSubClientProp.put("customSubclientFlag", true);
            fsSubClientProp.put("openvmsBackupDate", false);
            subClientProperties.put("fsContentOperationType", "OVERWRITE");
            subClientProperties.put("fsExcludeFilterOperationType", "DELETE");
            subClientProperties.put("fsIncludeFilterOperationType", "DELETE");

            final ObjectNode entity = requestBody.putObject("association").putArray("entity").addObject();
            entity.put("subclientId", Integer.parseInt(subclientId));
            entity.put("clientId", Integer.parseInt(clientId));
            entity.put("applicationId", Integer.parseInt(applicationId));
            entity.put("backupsetId", Integer.parseInt(backupsetId));
            entity.put("instanceId", Integer.parseInt(instanceId));
            entity.put("subclientName", subclientName);
            entity.put("backupsetName", backupsetName);

            final HttpJsonResponse response = executeJsonRequest("POST", "/Subclient/" + subclientId, requestBody);
            if (!response.isSuccessful()) {
                return false;
            }

            final JsonNode responseArray = OBJECT_MAPPER.readTree(response.body).path("response");
            return responseArray.isArray() && !responseArray.isEmpty()
                    && responseArray.get(0).path("errorCode").asInt(-1) == 0;
        } catch (final IOException e) {
            LOG.error("Failed to request updateBackupSet commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/V2/StoragePolicy/<storagePolicyId>/Copy/<copyId>
    // 해당 Storage Policy Copy가 일반 Primary Copy인지 확인
    public boolean isPrimaryStoragePolicyCopy(String storagePolicyId, String storagePolicyCopyId) {
        if (StringUtils.isAnyBlank(storagePolicyId, storagePolicyCopyId)) {
            return false;
        }
        try {
            final HttpResponse response = get("/V2/StoragePolicy/" + storagePolicyId + "/Copy/" + storagePolicyCopyId);
            checkResponseOK(response);
            if (response.getEntity() == null) {
                return false;
            }
            final String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            final JsonNode root = OBJECT_MAPPER.readTree(jsonString);
            if (root.path("error").path("errorCode").asInt(0) != 0) {
                return false;
            }
            final JsonNode copy = root.path("copy");
            if (!copy.isObject()) {
                return false;
            }
            final String responseCopyId = copy.path("StoragePolicyCopy").path("copyId").asText(null);
            if (!StringUtils.equals(storagePolicyCopyId, responseCopyId)) {
                return false;
            }
            final boolean isDefault = copy.path("isDefault").asInt(0) == 1;
            final boolean isSnapCopy = copy.path("isSnapCopy").asInt(0) == 1;
            return isDefault && !isSnapCopy;
        } catch (final IOException e) {
            LOG.error("Failed to request Commvault Storage Policy Copy. " + "storagePolicyId=[{}], copyId=[{}]: ",
                    storagePolicyId, storagePolicyCopyId, e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    public static final class JobRetentionInfo {
        private final String storagePolicyId;
        private final String storagePolicyCopyId;
        private final String retainedUntil;

        public JobRetentionInfo(String storagePolicyId, String storagePolicyCopyId, String retainedUntil) {
            this.storagePolicyId = storagePolicyId;
            this.storagePolicyCopyId = storagePolicyCopyId;
            this.retainedUntil = retainedUntil;
        }

        public String getStoragePolicyId() {
            return storagePolicyId;
        }

        public String getStoragePolicyCopyId() {
            return storagePolicyCopyId;
        }

        public String getRetainedUntil() {
            return retainedUntil;
        }
    }

    /** Exact completed artifact and primary-copy identity used by a retention request. */
    public static final class ArtifactRetention {
        public String jobId;
        public String storagePolicyId;
        public String copyId;
        public String commcellId;
        public long retainedUntil;
    }

    public static class RetentionRejected extends CloudRuntimeException {
        public RetentionRejected(String message) { super(message); }
    }

    public static final class RetentionUnsupported extends RetentionRejected {
        public RetentionUnsupported(String message) { super(message); }
    }

    /** A transport/service outage does not prove that a saved artifact is missing. */
    public static final class CatalogUnavailable extends CloudRuntimeException {
        public CatalogUnavailable(String message) { super(message); }
        public CatalogUnavailable(String message, Throwable cause) { super(message, cause); }
    }

    /** Read the actual copy expiration, never a calculated Plan retention date. */
    public ArtifactRetention artifactRetention(ThirdPartyBackupManifest.Artifact artifact, String vmName) {
        if (artifact == null || !artifact.completed || !positiveId(artifact.jobId)
                || !artifact.jobId.equals(artifact.externalId) || StringUtils.isAnyBlank(artifact.sourceHost, vmName)) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: incomplete artifact owner");
        }
        try {
            String response = getJobDetails(artifact.jobId);
            if (StringUtils.isBlank(response)) { throw new IOException("Backup JobDetails are unavailable"); }
            JsonNode detail = OBJECT_MAPPER.readTree(response).path("job").path("jobDetail");
            JsonNode general = detail.path("generalInfo");
            JsonNode source = general.path("subclient");
            String operation = general.path("operationType").asText(general.path("jobType").asText());
            if (!artifact.jobId.equals(general.path("jobId").asText()) || !"Backup".equalsIgnoreCase(operation)
                    || !"Completed".equals(readJobStatus(detail).getStatus())
                    || !artifact.sourceHost.equalsIgnoreCase(source.path("clientName").asText())
                    || !vmName.equals(source.path("backupsetName").asText())
                    || !positiveId(general.path("commcell").path("commCellId").asText())) {
                throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: backup Job identity differs from the artifact");
            }
            if (!browseVolumeArtifact(artifact, source)) {
                throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: required artifact is absent: " + artifact.jobId);
            }
            ArtifactRetention result = null;
            for (JobRetentionInfo copy : getJobRetentionInfo(artifact.jobId)) {
                if (!positiveId(copy.storagePolicyId) || !positiveId(copy.storagePolicyCopyId)) {
                    throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: invalid copy inventory");
                }
                if (!isPrimaryStoragePolicyCopy(copy.storagePolicyId, copy.storagePolicyCopyId)) { continue; }
                long until = positiveArtifactBackupTime(copy.retainedUntil);
                if (result != null || until <= 0) {
                    throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: primary expiration is missing or ambiguous");
                }
                result = new ArtifactRetention();
                result.jobId = artifact.jobId;
                result.storagePolicyId = copy.storagePolicyId;
                result.copyId = copy.storagePolicyCopyId;
                result.commcellId = general.path("commcell").path("commCellId").asText();
                result.retainedUntil = until;
            }
            if (result == null) { throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: primary copy is unavailable"); }
            return result;
        } catch (IOException error) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: cannot read artifact retention", error);
        }
    }

    /**
     * Extend only the selected job/copy. Callers persist intent before this call and
     * independently read the actual expiration afterwards; HTTP acceptance is not proof.
     * Schema: Commvault Plan Operations / Job Operations (RETAIN).
     */
    public void retainArtifact(ArtifactRetention expected, long target) {
        if (expected == null || !positiveId(expected.jobId) || !positiveId(expected.storagePolicyId)
                || !positiveId(expected.copyId) || !positiveId(expected.commcellId)
                || target <= expected.retainedUntil || target <= System.currentTimeMillis() / 1000) {
            throw new RetentionRejected("COMMVAULT_RETENTION_REJECTED: retention must extend an exact existing copy");
        }
        ObjectNode request = OBJECT_MAPPER.createObjectNode();
        request.put("opType", "RETAIN");
        request.put("storagePolicyId", Integer.parseInt(expected.storagePolicyId));
        request.put("copyId", Integer.parseInt(expected.copyId));
        request.put("commcellId", Integer.parseInt(expected.commcellId));
        request.putArray("jobIds").add(Integer.parseInt(expected.jobId));
        request.put("retainUntilTime", target);
        request.put("loadDependentJobs", false);
        request.put("loadArchiverJobs", false);
        try {
            HttpJsonResponse response = executeJsonRequest("POST", "/V4/Plan/BackupDestination/JobOperations", request);
            if (Set.of(404, 405).contains(response.statusCode)) {
                throw new RetentionUnsupported("COMMVAULT_RETENTION_UNSUPPORTED: Job Operations HTTP " + response.statusCode);
            }
            if (Set.of(400, 403).contains(response.statusCode)) {
                throw new RetentionRejected("COMMVAULT_RETENTION_REJECTED: Job Operations HTTP " + response.statusCode);
            }
            if (response.statusCode != HttpURLConnection.HTTP_OK) {
                throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: Job Operations HTTP " + response.statusCode);
            }
            JsonNode root = OBJECT_MAPPER.readTree(response.body);
            if (root == null || !root.isObject()) { throw new IOException("Invalid Job Operations response"); }
            if ((root.has("errorCode") && root.path("errorCode").asInt(-1) != 0)
                    || (root.has("error") && root.path("error").path("errorCode").asInt(-1) != 0)) {
                throw new RetentionRejected("COMMVAULT_RETENTION_REJECTED: " + root.path("error").path("errorMessage")
                        .asText(root.path("errorMessage").asText("Job Operations rejected the request")));
            }
        } catch (IOException error) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_UNCONFIRMED: retention request acceptance is unknown", error);
        }
    }

    private static boolean positiveId(String value) {
        if (value == null || !value.matches("[1-9][0-9]*")) { return false; }
        try { return Integer.parseInt(value) > 0; }
        catch (NumberFormatException error) { return false; }
    }

    // GET https://<commserveIp>/commandcenter/api/Job/<jobId>/AdvancedDetails?infoType=1
    // Job의 모든 Storage Policy Copy와 실제 retention 만료 시각(epoch seconds)을 한 번에 조회
    public List<JobRetentionInfo> getJobRetentionInfo(String jobId) {
        if (StringUtils.isBlank(jobId)) {
            return new ArrayList<>();
        }
        try {
            final HttpResponse response = get("/Job/" + jobId + "/AdvancedDetails?infoType=1");
            checkResponseOK(response);
            if (response.getEntity() == null) {
                return new ArrayList<>();
            }
            return parseJobRetentionInfo(EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
        } catch (final IOException e) {
            LOG.error("Failed to request Commvault job retention information. jobId=[{}]: ", jobId, e);
            checkResponseTimeOut(e);
        }
        return new ArrayList<>();
    }

    static List<JobRetentionInfo> parseJobRetentionInfo(String responseBody) throws IOException {
        final List<JobRetentionInfo> retentionInfo = new ArrayList<>();
        if (StringUtils.isBlank(responseBody)) {
            return retentionInfo;
        }
        final JsonNode policyList = OBJECT_MAPPER.readTree(responseBody).path("jobRetention").path("storagePolicyRetentionInfoList");
        if (!policyList.isArray()) {
            return retentionInfo;
        }
        for (JsonNode policy : policyList) {
            final String storagePolicyId = policy.path("storagePolicyId").asText(null);
            if (StringUtils.isBlank(storagePolicyId)) {
                continue;
            }
            final JsonNode copyList = policy.path("copyRetentionInfoList");
            if (!copyList.isArray()) {
                continue;
            }
            for (JsonNode copy : copyList) {
                final String copyId = copy.path("storagePolicyCopyId").asText(null);
                if (StringUtils.isNotBlank(copyId)) {
                    retentionInfo.add(new JobRetentionInfo(storagePolicyId, copyId, copy.path("retentionDays").asText(null)));
                }
            }
        }
        return retentionInfo;
    }

    /** Protect one prepared volume or metadata artifact with an external Full job. */
    private String createArtifactBackup(String subclientId, String storagePolicyId, String displayName, String commCellName, String clientId, String companyId,
            String companyName, String instanceName, String appName, String applicationId, String clientName, String backupsetId, String instanceId,
            String subclientGUID, String subclientName, String csGUID, String backupsetName, String correlation) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode taskInfo = requestBody.putObject("taskInfo");
            taskInfo.putObject("task").put("taskType", "IMMEDIATE");

            final ObjectNode association = taskInfo.putArray("associations").addObject();
            association.put("subclientId", Integer.parseInt(subclientId));
            association.put("storagePolicyId", Integer.parseInt(storagePolicyId));
            association.put("displayName", displayName);
            association.put("commCellName", commCellName);
            association.put("clientId", Integer.parseInt(clientId));
            final ObjectNode entityInfo = association.putObject("entityInfo");
            entityInfo.put("companyId", Integer.parseInt(companyId));
            entityInfo.put("companyName", companyName);
            association.put("instanceName", instanceName);
            association.put("appName", appName);
            association.put("applicationId", Integer.parseInt(applicationId));
            association.put("clientName", clientName);
            association.put("backupsetId", Integer.parseInt(backupsetId));
            association.put("instanceId", Integer.parseInt(instanceId));
            association.put("subclientGUID", subclientGUID);
            association.put("subclientName", subclientName);
            association.put("csGUID", csGUID);
            association.put("backupsetName", backupsetName);
            association.put("_type_", "SUBCLIENT_ENTITY");

            final ObjectNode subTask = taskInfo.putArray("subTasks").addObject();
            final ObjectNode subTaskInfo = subTask.putObject("subTask");
            subTaskInfo.put("subTaskType", "BACKUP");
            subTaskInfo.put("operationType", "BACKUP");
            final ObjectNode options = subTask.putObject("options");
            final ObjectNode backupOpts = options.putObject("backupOpts");
            backupOpts.put("backupLevel", "FULL");
            backupOpts.put("runIncrementalBackup", false);
            backupOpts.put("forceFullBackup", true);
            final ObjectNode commonOpts = options.putObject("commonOpts");
            commonOpts.put("overrideStoragePolicySettings", true);
            commonOpts.put("notifyUserOnJobCompletion", true);
            if (correlation != null) { commonOpts.put("jobDescription", correlation); }

            final HttpJsonResponse response = executeJsonRequest("POST", "/CreateTask", requestBody);
            return response.isSuccessful() ? extractJobIdsFromJsonString(response.body) : null;
        } catch (final IOException e) {
            LOG.error("Failed to request Commvault artifact backup: ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/JobDetails
    // 작업 상태를 주기적으로 조회하여 최종 작업 상태를 반환
    public JobStatusResult getJobStatusResult(String jobId) {
        return getJobStatusResult(jobId, 0);
    }

    public JobStatusResult getJobStatusResult(String jobId, long timeoutMillis) {
        String jobStatus = "Running";
        String failureReason = null;
        final long deadline = timeoutMillis > 0 ? System.currentTimeMillis() + timeoutMillis : Long.MAX_VALUE;

        while (true) {
            if (System.currentTimeMillis() >= deadline) {
                LOG.warn("Timed out waiting for Commvault job [{}] to complete. lastStatus=[{}], timeoutMillis=[{}]",
                        jobId, jobStatus, timeoutMillis);
                return new JobStatusResult("TimedOut", "Timed out waiting for Commvault job to complete.");
            }

            try {
                final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
                requestBody.put("jobId", Integer.parseInt(jobId));
                final HttpJsonResponse response = executeJsonRequest("POST", "/JobDetails", requestBody);
                if (response.statusCode != HttpURLConnection.HTTP_OK) {
                    LOG.warn("Failed to query Commvault job [{}]. statusCode=[{}], responseBody=[{}]",
                            jobId, response.statusCode, response.body);
                    return new JobStatusResult(null, null);
                }

                final JobStatusResult result = readJobStatus(OBJECT_MAPPER.readTree(response.body).path("job").path("jobDetail"));
                jobStatus = result.getStatus();
                failureReason = result.getFailureReason();
                if (!result.isTerminal() && !isActiveJobState(jobStatus)) {
                    return new JobStatusResult("Unconfirmed", "Unrecognized Commvault job state: " + jobStatus);
                }
                if (result.isTerminal()) {
                    if (!"Completed".equals(jobStatus)) {
                        LOG.error("Commvault job [{}] did not succeed. status=[{}], reason=[{}]", jobId, jobStatus, failureReason);
                    }
                    break;
                }

                try {
                    Thread.sleep(30000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOG.error("getJobStatus sleep interrupted", e);
                    return new JobStatusResult("Interrupted", "Thread interrupted while waiting for Commvault job.");
                }
            } catch (final IOException e) {
                LOG.error("Failed to request getJobStatus commvault api due to : ", e);
                checkResponseTimeOut(e);
                return new JobStatusResult(null, null);
            }
        }

        return new JobStatusResult(jobStatus, failureReason);
    }

    private static String canonicalJobState(String state) {
        String key = StringUtils.defaultString(state).toLowerCase(Locale.ROOT).replace("w/", "with").replaceAll("[^a-z]", "");
        if ("completed".equals(key)) { return "Completed"; }
        if (key.startsWith("completed") && key.contains("error")) { return "Completed w/ one or more errors"; }
        if (key.startsWith("completed") && key.contains("warning")) { return "Completed w/ one or more warnings"; }
        if ("failed".equals(key)) { return "Failed"; }
        if ("failedtostart".equals(key)) { return "Failed to Start"; }
        if (Set.of("killed", "canceled", "cancelled").contains(key)) { return "Killed"; }
        if ("committed".equals(key)) { return "Committed"; }
        return StringUtils.defaultString(state).trim();
    }

    private static boolean isTerminalJobState(String state) {
        return state != null && Set.of("Completed", "Completed w/ one or more errors", "Completed w/ one or more warnings",
                "Committed", "Failed", "Failed to Start", "Killed").contains(state);
    }

    private static boolean isActiveJobState(String state) {
        String key = StringUtils.defaultString(state).toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        return Set.of("running", "pending", "queued", "waiting", "suspended", "suspendpending", "interruptpending",
                "killpending", "inactive", "idle", "starting", "waitingforclient", "danglingcleanup", "waitingforresources").contains(key);
    }

    private static JobStatusResult readJobStatus(JsonNode detail) {
        String original = detail.path("progressInfo").path("state").asText();
        String state = canonicalJobState(original);
        List<String> reasons = new ArrayList<>();
        collectJobFailureDetails(detail, reasons);
        if ("Completed".equals(state) && hasFailedJobItems(detail)) {
            state = "Completed w/ one or more errors";
        }
        boolean terminal = isTerminalJobState(state);
        if (!terminal && !isActiveJobState(state)
                && (detail.path("detailInfo").path("endTime").asLong(0) > 0 || state.toLowerCase(Locale.ROOT).startsWith("completed"))) {
            reasons.add("Unrecognized terminal state: " + original);
            state = "Unconfirmed";
            terminal = true;
        }
        String reason = "Completed".equals(state) ? null : StringUtils.abbreviate(String.join("; ", reasons), 2048);
        if (terminal && !"Completed".equals(state) && StringUtils.isBlank(reason)) {
            reason = "External job ended as " + original + "; detailed failure information is unavailable";
        }
        return new JobStatusResult(state, reason, terminal);
    }

    private static boolean hasFailedJobItems(JsonNode node) {
        if (node.isObject()) {
            java.util.Iterator<java.util.Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                java.util.Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                if (Set.of("totalFailedFiles", "totalFailedFolders", "backupFileFailures", "backupFolderFailures",
                        "restoreFileFailures", "restoreFolderFailures", "scanFileFailures", "scanFolderFailures", "skippedItems").contains(key) && !field.getValue().isNull()) {
                    // Negative values are Commvault's unavailable-counter sentinel.
                    String value = field.getValue().asText();
                    if (!value.matches("-?[0-9]+") || field.getValue().asLong(Long.MAX_VALUE) > 0) { return true; }
                }
                if ("failures".equals(key) && field.getValue().isTextual()
                        && field.getValue().asText().matches("(?i).*\\b[1-9][0-9]*\\s+(?:Files?|Folders?).*")) { return true; }
                if (hasFailedJobItems(field.getValue())) { return true; }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) { if (hasFailedJobItems(child)) { return true; } }
        }
        return false;
    }

    private static void collectJobFailureDetails(JsonNode node, List<String> reasons) {
        if (reasons.size() >= 20) { return; }
        if (node.isObject()) {
            java.util.Iterator<java.util.Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext() && reasons.size() < 20) {
                java.util.Map.Entry<String, JsonNode> field = fields.next();
                if (Set.of("reasonForJobDelay", "pendingReason", "errorMessage", "failureReason", "errorDescription", "errorCode",
                        "totalFailedFiles", "totalFailedFolders", "backupFileFailures", "backupFolderFailures", "restoreFileFailures",
                        "restoreFolderFailures", "scanFileFailures", "scanFolderFailures", "skippedItems", "failures").contains(field.getKey())
                        && field.getValue().isValueNode() && !field.getValue().isNull()) {
                    String value = field.getValue().asText().replaceAll("\\s+", " ").trim();
                    if (StringUtils.isNotBlank(value) && !"0".equals(value)) {
                        reasons.add(field.getKey() + "=" + StringUtils.abbreviate(value, 512));
                    }
                }
                collectJobFailureDetails(field.getValue(), reasons);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) { collectJobFailureDetails(child, reasons); }
        }
    }

    public static final class JobStatusResult {
        private final String status;
        private final String failureReason;
        private final boolean terminal;

        public JobStatusResult(final String status, final String failureReason) {
            this(status, failureReason, isTerminalJobState(status));
        }

        private JobStatusResult(final String status, final String failureReason, final boolean terminal) {
            this.status = status;
            this.failureReason = failureReason;
            this.terminal = terminal;
        }

        public boolean isTerminal() {
            return terminal;
        }

        public String getStatus() {
            return status;
        }

        public String getFailureReason() {
            return failureReason;
        }
    }

    // POST https://<commserveIp>/commandcenter/api/JobDetails
    // 작업의 상세 정보 조회하는 API
    /** Submit precisely one staged artifact; polling must never wait for the external job. */
    public ThirdPartyBackupManifest.Artifact backupVolumeArtifact(final String hostName, final String vmName,
            final String planId, final ThirdPartyBackupManifest.Artifact artifact) {
        if (StringUtils.isNotBlank(artifact.jobId)) {
            final String response = getJobDetails(artifact.jobId);
            if (StringUtils.isBlank(response)) {
                return artifact;
            }
            try {
                final JsonNode job = OBJECT_MAPPER.readTree(response).path("job").path("jobDetail");
                final JobStatusResult status = readJobStatus(job);
                final String state = status.getStatus();
                if ("Completed".equals(state)) {
                    artifact.externalId = artifact.jobId;
                    artifact.completed = true;
                    artifact.externalTerminal = true;
                    artifact.backupTime = job.path("detailInfo").path("endTime").asText(null);
                } else if (status.isTerminal()) {
                    artifact.externalTerminal = true;
                    artifact.externalFailure = "Commvault artifact job did not complete successfully: " + artifact.jobId + " (" + state + "): "
                            + status.getFailureReason();
                }
                return artifact;
            } catch (IOException e) {
                throw new CloudRuntimeException("Unable to read Commvault artifact job status", e);
            }
        }
        final String clientId = getClientId(hostName);
        final String subclient = getSubclient(clientId, vmName);
        if (StringUtils.isBlank(subclient)) {
            throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Commvault artifact subclient is missing for " + vmName);
        }
        boolean submitted = false;
        try {
            final JsonNode entity = OBJECT_MAPPER.readTree(subclient);
            if (!updateBackupSet(artifact.path, entity.path("subclientId").asText(), clientId,
                    entity.path("applicationId").asText(), entity.path("backupsetId").asText(),
                    entity.path("instanceId").asText(), entity.path("subclientName").asText(), entity.path("backupsetName").asText())) {
                throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Unable to select the Commvault volume artifact path");
            }
            final String planName = getPlanName(planId);
            final String storagePolicy = planName == null ? null : getStoragePolicyId(planName);
            if (storagePolicy == null) {
                throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Commvault artifact storage policy is missing");
            }
            submitted = true;
            artifact.jobId = createArtifactBackup(entity.path("subclientId").asText(), storagePolicy,
                    entity.path("displayName").asText(), entity.path("commCellName").asText(), clientId,
                    entity.path("entityInfo").path("companyId").asText(), entity.path("entityInfo").path("companyName").asText(),
                    entity.path("instanceName").asText(), entity.path("appName").asText(), entity.path("applicationId").asText(),
                    entity.path("clientName").asText(), entity.path("backupsetId").asText(), entity.path("instanceId").asText(),
                    entity.path("subclientGUID").asText(), entity.path("subclientName").asText(), entity.path("csGUID").asText(),
                    entity.path("backupsetName").asText(), backupCorrelation(artifact));
            // RBD/QCOW2 source deltas are already artifacts: protect each complete artifact with an external Full job.
            if (StringUtils.isBlank(artifact.jobId) || !artifact.jobId.matches("[0-9]+")) {
                throw new CloudRuntimeException("Commvault did not return one artifact job ID");
            }
            return artifact;
        } catch (IOException e) {
            if (!submitted) { throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Cannot read Commvault backup configuration", e); }
            throw new CloudRuntimeException("Unable to submit Commvault volume artifact", e);
        }
    }

    /** Cache only within one VM synchronization; ancestor jobs are shared by multiple recovery points. */
    public ThirdPartyBackupVolumeService.ArtifactInventory volumeArtifactInventory(String vmName) {
        java.util.Map<String, JsonNode> entities = new java.util.HashMap<>();
        java.util.Map<String, Boolean> availability = new java.util.HashMap<>();
        return artifact -> availability.computeIfAbsent(artifact.sourceHost + ":" + artifact.jobId + ":" + artifact.path, key -> {
            if (StringUtils.isBlank(artifact.sourceHost) || StringUtils.isBlank(artifact.jobId)) {
                throw new CloudRuntimeException("Commvault artifact source and job reference are required");
            }
            JsonNode entity = entities.computeIfAbsent(artifact.sourceHost, source -> {
                String clientId = getClientId(source);
                String subclient = getSubclient(clientId, vmName);
                if (StringUtils.isBlank(clientId) || StringUtils.isBlank(subclient)) {
                    throw new CloudRuntimeException("Commvault source subclient could not be confirmed");
                }
                try {
                    ObjectNode value = (ObjectNode) OBJECT_MAPPER.readTree(subclient);
                    value.put("clientId", clientId);
                    value.put("clientName", source);
                    return value;
                } catch (IOException e) { throw new CloudRuntimeException("Cannot read Commvault source subclient", e); }
            });
            return browseVolumeArtifact(artifact, entity);
        });
    }

    /** Browse the saved point in time, including files subsequently unlinked from staging.
     * Schema: https://documentation.commvault.com/2023e/commcell-console/rest_api_post_browse.html
     */
    private boolean browseVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, JsonNode source) {
        return browseVolumeArtifact(artifact, source, false);
    }

    public ThirdPartyBackupManifest.Artifact linkVolumeArtifact(String vmName, ThirdPartyBackupManifest.Artifact artifact, String jobId) {
        if (!jobId.matches("[0-9]+")) { throw new CloudRuntimeException("Commvault requires a numeric external Job ID"); }
        try {
            String clientId = getClientId(artifact.sourceHost);
            String subclient = getSubclient(clientId, vmName);
            String details = getJobDetails(jobId);
            if (StringUtils.isBlank(details) || StringUtils.isBlank(subclient)) {
                throw new CloudRuntimeException("Commvault task identity is unavailable");
            }
            JsonNode root = OBJECT_MAPPER.readTree(details);
            JsonNode source = root.path("job").path("jobDetail").path("generalInfo").path("subclient");
            JsonNode expected = OBJECT_MAPPER.readTree(subclient);
            String correlation = backupCorrelation(artifact);
            if ((!root.findValuesAsText("jobDescription").contains(correlation) && !root.findValuesAsText("description").contains(correlation))
                    || !clientId.equals(source.path("clientId").asText())
                    || !expected.path("subclientId").asText().matches("[0-9]+")
                    || !expected.path("subclientId").asText().equals(source.path("subclientId").asText())) {
                throw new CloudRuntimeException("Commvault Job ID does not match the exact VM, volume, timestamp and backup operation");
            }
            artifact.jobId = jobId;
            return recoverVolumeArtifact(vmName, artifact);
        } catch (IOException e) { throw new CloudRuntimeException("Unable to verify Commvault task identity", e); }
    }

    public ThirdPartyBackupManifest.Artifact recoverVolumeArtifact(String vmName, ThirdPartyBackupManifest.Artifact artifact) {
        if (StringUtils.isBlank(artifact.jobId)) {
            String clientId = getClientId(artifact.sourceHost);
            if (StringUtils.isBlank(clientId)) { return null; }
            String recovered = findCorrelatedJob(clientId, "backup", backupCorrelation(artifact), artifact.submittedAt);
            if (recovered != null) {
                artifact.jobId = recovered;
                return backupVolumeArtifact(null, null, null, artifact);
            }
            String subclient = getSubclient(clientId, vmName);
            if (StringUtils.isBlank(clientId) || StringUtils.isBlank(subclient)) { return null; }
            try {
                ObjectNode entity = (ObjectNode) OBJECT_MAPPER.readTree(subclient);
                entity.put("clientId", clientId);
                if (!browseVolumeArtifact(artifact, entity, true)) { return null; }
            } catch (IOException e) { throw new CloudRuntimeException("Cannot read artifact recovery catalog", e); }
        }
        return backupVolumeArtifact(null, null, null, artifact);
    }

    private String backupCorrelation(ThirdPartyBackupManifest.Artifact artifact) {
        return "ABLESTACK-BACKUP-" + artifact.backupUuid + "-"
                + java.util.UUID.nameUUIDFromBytes(artifact.path.getBytes(StandardCharsets.UTF_8));
    }

    /** Recover only a uniquely tagged task. Time and client filters alone are never sufficient. */
    private String findCorrelatedJob(String clientId, String filter, String correlation, long submittedAt) {
        if (StringUtils.isBlank(clientId) || !clientId.matches("[0-9]+") || submittedAt <= 0) { return null; }
        long lookup = Math.max(3600, (System.currentTimeMillis() - submittedAt) / 1000 + 3600);
        java.util.Set<String> matches = new java.util.HashSet<>();
        try {
            int offset = 0;
            for (int page = 0; page < 100; page++) {
                HttpResponse response = executeAuthenticatedRequest("GET", "/Job?clientId=" + clientId
                        + "&completedJobLookupTime=" + lookup + "&jobCategory=All&jobFilter=" + filter,
                        java.util.Map.of("limit", "100", "offset", String.valueOf(offset)));
                checkResponseOK(response);
                JsonNode root = OBJECT_MAPPER.readTree(EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
                JsonNode jobs = root.path("jobs");
                if (!jobs.isArray() || !root.path("totalRecordsWithoutPaging").canConvertToInt()) {
                    throw new CloudRuntimeException("Commvault task recovery returned an incomplete job list");
                }
                int total = root.path("totalRecordsWithoutPaging").asInt();
                for (JsonNode job : jobs) {
                    String id = job.path("jobSummary").path("jobId").asText();
                    if (!id.matches("[0-9]+")) { throw new CloudRuntimeException("Commvault task recovery returned an invalid job ID"); }
                    String details = getJobDetails(id);
                    if (StringUtils.isBlank(details)) { throw new CloudRuntimeException("Commvault task details are unavailable"); }
                    JsonNode detail = OBJECT_MAPPER.readTree(details);
                    if (job.findValuesAsText("jobDescription").contains(correlation)
                            || job.findValuesAsText("description").contains(correlation)
                            || detail.findValuesAsText("jobDescription").contains(correlation)
                            || detail.findValuesAsText("description").contains(correlation)) { matches.add(id); }
                }
                if (matches.size() > 1) { throw new CloudRuntimeException("Commvault task correlation is ambiguous"); }
                offset += jobs.size();
                if (offset >= total) { return matches.isEmpty() ? null : matches.iterator().next(); }
                if (jobs.isEmpty()) { throw new CloudRuntimeException("Commvault task recovery paging is incomplete"); }
            }
            throw new CloudRuntimeException("Commvault task recovery exceeded its paging limit");
        } catch (IOException e) { throw new CloudRuntimeException("Unable to reconcile Commvault task submission", e); }
    }

    // 저장된 조회 시각이 없으면 같은 백업 작업의 완료 시각을 확인한다.
    private long artifactBackupTime(ThirdPartyBackupManifest.Artifact artifact, JsonNode source) {
        final long saved = positiveArtifactBackupTime(artifact.backupTime);
        if (saved > 0) { return saved; }
        if (StringUtils.isBlank(artifact.jobId) || !artifact.jobId.matches("[1-9][0-9]*")) {
            throw new CloudRuntimeException("Commvault artifact backup time is unavailable: a backup Job ID is required");
        }
        try {
            final String response = getJobDetails(artifact.jobId);
            if (StringUtils.isBlank(response)) {
                throw new CloudRuntimeException("Commvault artifact backup time is unavailable for backup job " + artifact.jobId);
            }
            final JsonNode detail = OBJECT_MAPPER.readTree(response).path("job").path("jobDetail");
            final JsonNode general = detail.path("generalInfo");
            final String operation = general.path("operationType").asText(general.path("jobType").asText());
            final String jobType = general.path("jobType").asText();
            if (!artifact.jobId.equals(general.path("jobId").asText()) || !"Backup".equalsIgnoreCase(operation)
                    || (StringUtils.isNotBlank(jobType) && !"Backup".equalsIgnoreCase(jobType))
                    || !"Completed".equalsIgnoreCase(detail.path("progressInfo").path("state").asText())) {
                throw new CloudRuntimeException("Commvault artifact backup time requires the matching completed Backup job: " + artifact.jobId);
            }
            final JsonNode entity = general.path("subclient");
            if (!artifact.sourceHost.equalsIgnoreCase(entity.path("clientName").asText())) {
                throw new CloudRuntimeException("Commvault backup job source host does not match the artifact: " + artifact.jobId);
            }
            for (String field : List.of("clientId", "applicationId", "backupsetId", "instanceId", "subclientId", "backupsetName")) {
                if (StringUtils.isBlank(source.path(field).asText()) || !source.path(field).asText().equals(entity.path(field).asText())) {
                    throw new CloudRuntimeException("Commvault backup job source does not match the artifact: " + artifact.jobId);
                }
            }
            final long confirmed = positiveArtifactBackupTime(detail.path("detailInfo").path("endTime").asText(null));
            if (confirmed <= 0) {
                throw new CloudRuntimeException("Commvault artifact backup time is unavailable for backup job " + artifact.jobId);
            }
            // 복원 계획에 저장된 메타데이터는 바꾸지 않고 이번 카탈로그 조회에만 사용한다.
            return confirmed;
        } catch (IOException e) {
            throw new CloudRuntimeException("Unable to read Commvault artifact backup time for job " + artifact.jobId, e);
        }
    }

    private static long positiveArtifactBackupTime(String value) {
        if (StringUtils.isBlank(value) || !value.matches("[0-9]+")) { return 0; }
        try {
            final long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : 0;
        } catch (NumberFormatException e) { return 0; }
    }

    private boolean browseVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, JsonNode source, boolean recover) {
        java.nio.file.Path artifactPath = java.nio.file.Path.of(artifact.path).normalize();
        // Metadata is a directory backup; its manifest is the required metadata artifact.
        boolean metadata = artifactPath.getFileName().toString().equals(artifact.checkpointName)
                || artifactPath.getFileName().toString().matches("[0-9]{4}(\\.[0-9]{2}){5}\\.[0-9]{3}");
        String expected = (metadata ? artifactPath.resolve(ThirdPartyBackupManifest.FILE_NAME) : artifactPath).toString();
        String directory = java.nio.file.Path.of(expected).getParent().toString();
        ObjectNode request = OBJECT_MAPPER.createObjectNode();
        // Match Commvault's SDK JSON enum instead of the lowercase XML operation name.
        request.put("opType", 0);
        ObjectNode entity = request.putObject("entity");
        for (String key : List.of("clientId", "applicationId", "subclientId", "backupsetId", "instanceId")) {
            String value = source.path(key).asText();
            if (!value.matches("[0-9]+")) { throw new CloudRuntimeException("Commvault browse entity is incomplete"); }
            entity.put(key, Long.parseLong(value));
        }
        entity.put("clientName", artifact.sourceHost);
        long backupTime = recover ? System.currentTimeMillis() / 1000 : artifactBackupTime(artifact, source);
        if (backupTime <= 0) { throw new CloudRuntimeException("Commvault artifact backup time is invalid"); }
        request.putObject("timeRange").put("toTime", backupTime);
        request.set("paths", buildPathsJson(directory));
        request.putObject("options").put("showDeletedFiles", true).put("restoreIndex", true);
        request.putObject("mode").put("mode", 2);
        ArrayNode queries = request.putArray("queries");
        queries.addObject().put("type", 0).put("queryId", "dataQuery").putObject("dataParam")
                .putObject("paging").put("firstNode", 0).put("skipNode", 0).put("pageSize", 1000);
        queries.addObject().put("type", 1).put("queryId", "countQuery").putObject("aggrParam")
                .put("aggrType", 4).put("field", 0);
        try {
            HttpJsonResponse response = executeJsonRequest("POST", "/DoBrowse", request);
            if (!response.isSuccessful() || StringUtils.isBlank(response.body)) {
                throw catalogQueryFailure(response);
            }
            JsonNode root = OBJECT_MAPPER.readTree(response.body);
            if (root == null || !root.isObject() || catalogBrowseHasError(root)
                    || !root.path("browseResponses").isArray() || root.path("browseResponses").isEmpty()) {
                throw catalogBrowseFailure(response, root, "Commvault artifact catalog response is incomplete");
            }
            JsonNode responses = root.path("browseResponses");
            long count = -1;
            int rows = 0;
            boolean dataReceived = false;
            boolean exists = false;
            String recoveredJob = null;
            for (JsonNode browse : responses) {
                JsonNode result = browse.path("browseResult");
                int responseType = browse.path("respType").asInt(-1);
                if (catalogBrowseHasError(browse)
                        || (responseType != 0 && (responseType != 5 || !result.isMissingNode()))) {
                    throw catalogBrowseFailure(response, browse, "Commvault artifact browse has not completed successfully");
                }
                // JSON browse responses also include a type 5 notification without query results.
                // It does not replace the required data and count queries below.
                if (responseType == 5) { continue; }
                if (!result.isObject() || result.path("hasMoreData").asBoolean(false)) {
                    throw catalogBrowseFailure(response, browse, "Commvault artifact browse results are incomplete");
                }
                if ("countQuery".equals(result.path("queryId").asText())) {
                    count = catalogArtifactCount(result.path("aggrResultSet"));
                } else if ("dataQuery".equals(result.path("queryId").asText())) {
                    dataReceived = true;
                    JsonNode data = result.path("dataResultSet");
                    if (!data.isMissingNode() && !data.isArray()) {
                        throw new CloudRuntimeException("Commvault artifact browse data is malformed");
                    }
                    for (JsonNode item : data) {
                        rows++;
                        String path = item.path("displayPath").asText(item.path("path").asText());
                        String normalized = java.nio.file.Path.of(path.replace('\\', '/')).normalize().toString();
                        if (!normalized.startsWith(directory + "/")) {
                            throw new CloudRuntimeException("Commvault catalog returned an unexpected artifact path");
                        }
                        if (expected.equals(normalized)) {
                            String job = item.path("advancedData").path("backupJobId").asText();
                            if (!job.matches("[0-9]+") || (!recover && !artifact.jobId.equals(job))
                                    || (recoveredJob != null && !recoveredJob.equals(job))) {
                                throw new CloudRuntimeException("Commvault catalog artifact does not identify its saved backup job");
                            }
                            exists = true;
                            recoveredJob = job;
                        }
                    }
                }
            }
            if (!dataReceived || count < 0 || count != rows || count >= 1000) {
                throw new CloudRuntimeException("Commvault artifact catalog query is empty or truncated");
            }
            if (recover && exists) { artifact.jobId = recoveredJob; }
            return exists;
        } catch (IOException e) {
            if (e instanceof com.fasterxml.jackson.core.JsonProcessingException) {
                throw new CloudRuntimeException("Cannot read Commvault artifact catalog", e);
            }
            throw new CatalogUnavailable("Cannot read Commvault artifact catalog", e);
        }
    }

    private long catalogArtifactCount(JsonNode aggregate) {
        // JSON returns an array; retain the legacy single-object representation as well.
        if (aggregate.isArray()) {
            if (aggregate.size() != 1) {
                throw new CloudRuntimeException("Commvault artifact browse count is missing or ambiguous");
            }
            aggregate = aggregate.get(0);
        }
        JsonNode value = aggregate.has("result") ? aggregate.path("result") : aggregate.path("count");
        long count = value.asLong(-1);
        if (!aggregate.isObject() || !value.asText().matches("[0-9]+") || count < 0
                || (aggregate.has("count") && (!aggregate.path("count").asText().matches("[0-9]+")
                        || aggregate.path("count").asLong(-1) != count))) {
            throw new CloudRuntimeException("Commvault artifact browse count is malformed or inconsistent");
        }
        return count;
    }

    private boolean catalogBrowseHasError(JsonNode browse) {
        if (browse.has("errorCode") && browse.path("errorCode").asLong(-1) != 0) { return true; }
        JsonNode messages = browse.path("messages");
        if (!messages.isMissingNode() && !messages.isArray()) { return true; }
        for (JsonNode message : messages) {
            if (message.path("errorCode").asLong(-1) != 0) { return true; }
        }
        return false;
    }

    private CloudRuntimeException catalogBrowseFailure(HttpJsonResponse response, JsonNode browse, String reason) {
        StringBuilder message = new StringBuilder(reason).append(" (/DoBrowse, HTTP ")
                .append(response.statusCode).append(")");
        if (browse != null) {
            if (browse.path("respType").isValueNode()) {
                message.append("; respType=").append(StringUtils.abbreviate(browse.path("respType").asText(), 64));
            }
            appendCatalogServiceError(message, browse);
        }
        return new CloudRuntimeException(message.toString());
    }

    private void appendCatalogServiceError(StringBuilder message, JsonNode error) {
        if (error.path("errorCode").isValueNode()) {
            message.append("; errorCode=").append(StringUtils.abbreviate(error.path("errorCode").asText(), 64));
        }
        if (error.path("errorMessage").isTextual()) {
            String reason = error.path("errorMessage").asText().replaceAll("\\s+", " ").trim();
            message.append("; ").append(StringUtils.abbreviate(reason, 512));
        }
        for (JsonNode detail : error.path("messages")) {
            if (detail.path("errorCode").asLong(-1) != 0) {
                // Commvault's SDK reads service failures from browseResponses[].messages[].
                if (detail.path("errorCode").isValueNode()) {
                    message.append("; errorCode=").append(StringUtils.abbreviate(detail.path("errorCode").asText(), 64));
                }
                if (detail.path("errorMessage").isTextual()) {
                    String reason = detail.path("errorMessage").asText().replaceAll("\\s+", " ").trim();
                    message.append("; ").append(StringUtils.abbreviate(reason, 512));
                }
                break;
            }
        }
    }

    private CloudRuntimeException catalogQueryFailure(HttpJsonResponse response) {
        StringBuilder message = new StringBuilder("Commvault artifact catalog query failed (/DoBrowse, HTTP ")
                .append(response.statusCode).append(")");
        if (StringUtils.isBlank(response.body)) {
            message.append(": empty response");
        } else {
            // Keep the service error useful without exposing an entire response or HTML error page.
            try {
                JsonNode error = OBJECT_MAPPER.readTree(response.body);
                if (error != null) { appendCatalogServiceError(message, error); }
            } catch (IOException ignored) {
                // The HTTP status remains available even when an intermediary returns non-JSON.
            }
        }
        if (java.util.Set.of(408, 429, 500, 502, 503, 504).contains(response.statusCode)) {
            return new CatalogUnavailable(message.toString());
        }
        return new CloudRuntimeException(message.toString());
    }

    /** Erase only the unique staged path owned by this artifact, using its original Host's subclient. */
    public boolean deleteVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, String vmName) {
        if (StringUtils.isBlank(artifact.sourceHost)) { throw new CloudRuntimeException("Artifact source Host is missing"); }
        if (!artifact.completed) {
            String details = getJobDetails(artifact.jobId);
            if (StringUtils.isBlank(details)) { throw new CloudRuntimeException("External artifact job outcome cannot be confirmed"); }
            try {
                JobStatusResult status = readJobStatus(OBJECT_MAPPER.readTree(details).path("job").path("jobDetail"));
                if (!status.isTerminal()) {
                    throw new CloudRuntimeException("Cannot erase an artifact while its external job is active or unconfirmed");
                }
            } catch (IOException e) { throw new CloudRuntimeException("Unable to read artifact job status", e); }
        }
        String clientId = getClientId(artifact.sourceHost);
        String subclient = getSubclient(clientId, vmName);
        if (StringUtils.isBlank(subclient)) { throw new CloudRuntimeException("Artifact source subclient is unavailable"); }
        try {
            JsonNode entity = OBJECT_MAPPER.readTree(subclient);
            return deleteBackup(entity.path("subclientId").asText(), entity.path("applicationId").asText(),
                    entity.path("instanceId").asText(), clientId, artifact.sourceHost, entity.path("backupsetId").asText(), artifact.path);
        } catch (IOException e) { throw new CloudRuntimeException("Unable to read artifact source subclient", e); }
    }

    public String getJobDetails(String jobId) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            requestBody.put("jobId", Integer.parseInt(jobId));
            final HttpJsonResponse response = executeJsonRequest("POST", "/JobDetails", requestBody);
            return response.statusCode == HttpURLConnection.HTTP_OK ? response.body : null;
        } catch (final IOException e) {
            LOG.error("Failed to request getJobDetails commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/DoBrowse
    // commvault의 브라우저단에서 백업 목록에서 조회되지 않도록 삭제하는 API
    public boolean deleteBackup(String subclientId, String applicationId, String instanceId, String clientId, String clientName, String backupsetId, String path) {
        if (StringUtils.isBlank(path)) {
            LOG.warn("Refusing Commvault DoEndUserErase request because backup path is blank.");
            return false;
        }

        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            requestBody.put("opType", "DoEndUserErase");

            final ObjectNode entity = requestBody.putObject("entity");
            entity.put("subclientId", Integer.parseInt(subclientId));
            entity.put("applicationId", Integer.parseInt(applicationId));
            entity.put("instanceId", Integer.parseInt(instanceId));
            entity.put("clientId", Integer.parseInt(clientId));
            entity.put("clientName", clientName);
            entity.put("backupsetId", Integer.parseInt(backupsetId));

            requestBody.putObject("advOptions").put("copyPrecedence", 0);
            final ObjectNode query = requestBody.putArray("queries").addObject();
            query.put("type", "DATA");
            query.put("queryId", "dataQuery");
            requestBody.set("paths", buildPathsJson(path));

            final HttpJsonResponse response = executeJsonRequest("POST", "/DoBrowse", requestBody);
            if (!response.isSuccessful()) {
                return false;
            }

            final JsonNode root = OBJECT_MAPPER.readTree(response.body);
            if (root.path("errorCode").asInt(0) != 0) {
                return false;
            }

            final JsonNode browseResponses = root.path("browseResponses");
            if (browseResponses.isArray()) {
                for (final JsonNode browseResponse : browseResponses) {
                    final int respType = browseResponse.path("respType").asInt(-1);
                    if (respType == 1) {
                        return false;
                    }
                    if (respType == 5) {
                        return true;
                    }
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request deleteBackup commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIp>/commandcenter/api/Backupset?clientName=<hostName>
    // 호스트의 VM File System BackupSet을 조회하여 없는 경우 null, 있는 경우 backupsetGUID 반환
    public String getVmBackupSetGuid(String hostName, String backupsetName) {
        try {
            final HttpResponse response = get("/Backupset?clientName=" + hostName);
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode backupSets = root.path("backupsetProperties");
            if (!backupSets.isArray() || backupSets.isEmpty()) {
                return null;
            }
            for (JsonNode item : backupSets) {
                JsonNode entity = item.path("backupSetEntity");
                String currentBackupsetName = entity.path("backupsetName").asText();
                String applicationId = entity.path("applicationId").asText();
                if (backupsetName.equals(currentBackupsetName) && "29".equals(applicationId)) {
                    String backupsetGuid = entity.path("backupsetGUID").asText();
                    if (StringUtils.isNotBlank(backupsetGuid)) {
                        return backupsetGuid;
                    }
                    return null;
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getVmBackupSetGuid commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/CreateTask
    // 복원 실행 API
    public String restoreFullVM(String subclientId, String displayName, String backupsetGUID, String clientId, String companyId, String companyName, String instanceName, String appName, String applicationId, String clientName, String backupsetId, String instanceId, String backupsetName, String commCellId, String endTime, String path) {
        return restoreFiles(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName, appName,
                applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, path, null, null, null);
    }

    private String restoreFiles(String subclientId, String displayName, String backupsetGUID, String clientId, String companyId,
            String companyName, String instanceName, String appName, String applicationId, String clientName, String backupsetId,
            String instanceId, String backupsetName, String commCellId, String endTime, String path,
            String destinationClientId, String destinationClientName, String destinationPath) {
        return restoreFiles(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName, appName,
                applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, path,
                destinationClientId, destinationClientName, destinationPath, null);
    }

    private String restoreFiles(String subclientId, String displayName, String backupsetGUID, String clientId, String companyId,
            String companyName, String instanceName, String appName, String applicationId, String clientName, String backupsetId,
            String instanceId, String backupsetName, String commCellId, String endTime, String path,
            String destinationClientId, String destinationClientName, String destinationPath, String correlation) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode taskInfo = requestBody.putObject("taskInfo");
            final ObjectNode task = taskInfo.putObject("task");
            task.put("taskType", "IMMEDIATE");
            task.put("initiatedFrom", "GUI");

            final ObjectNode association = taskInfo.putArray("associations").addObject();
            association.put("subclientId", Integer.parseInt(subclientId));
            association.put("displayName", displayName);
            association.put("backupsetGUID", backupsetGUID);
            association.put("clientId", Integer.parseInt(clientId));
            final ObjectNode entityInfo = association.putObject("entityInfo");
            entityInfo.put("companyId", Integer.parseInt(companyId));
            entityInfo.put("companyName", companyName);
            association.put("instanceName", instanceName);
            association.put("appName", appName);
            association.put("applicationId", Integer.parseInt(applicationId));
            association.put("clientName", clientName);
            association.putObject("flags");
            association.put("backupsetId", Integer.parseInt(backupsetId));
            association.put("instanceId", Integer.parseInt(instanceId));
            association.put("backupsetName", backupsetName);
            association.put("_type_", "SUBCLIENT_ENTITY");

            final ObjectNode subTask = taskInfo.putArray("subTasks").addObject();
            final ObjectNode subTaskInfo = subTask.putObject("subTask");
            subTaskInfo.put("subTaskType", "RESTORE");
            subTaskInfo.put("operationType", "RESTORE");

            final ObjectNode options = subTask.putObject("options");
            if (correlation != null) { options.putObject("commonOpts").put("jobDescription", correlation); }
            final ObjectNode restoreOptions = options.putObject("restoreOptions");
            final ObjectNode browseOption = restoreOptions.putObject("browseOption");
            browseOption.put("commCellId", Integer.parseInt(commCellId));
            final ObjectNode browseBackupset = browseOption.putObject("backupset");
            browseBackupset.put("backupsetId", Integer.parseInt(backupsetId));
            browseBackupset.put("clientId", Integer.parseInt(clientId));
            browseOption.putObject("timeRange").put("toTime", Long.parseLong(endTime));
            browseOption.put("browseJobCommCellId", Integer.parseInt(commCellId));

            final ObjectNode destination = restoreOptions.putObject("destination");
            final ObjectNode destClient = destination.putObject("destClient");
            destClient.put("clientId", Integer.parseInt(destinationClientId == null ? clientId : destinationClientId));
            destClient.put("clientName", destinationClientName == null ? clientName : destinationClientName);
            destination.put("destAppId", Integer.parseInt(applicationId));
            destination.put("inPlace", destinationPath == null);
            if (destinationPath != null) { destination.putArray("destPath").add(destinationPath); }
            destination.putObject("destinationInstance").put("applicationId", 0);
            destination.put("noOfStreams", 10);

            restoreOptions.put("restoreACLsType", "ACL_DATA");
            restoreOptions.putObject("qrOption").put("destAppTypeId", Integer.parseInt(applicationId));
            restoreOptions.putObject("volumeRstOption").put("volumeLeveRestore", false);
            restoreOptions.putObject("virtualServerRstOption");

            final ObjectNode fileOption = restoreOptions.putObject("fileOption");
            fileOption.set("sourceItem", convertPathToJsonArray(path));
            fileOption.putObject("fsCloneOptions").put("cloneMountPath", "");
            restoreOptions.putObject("impersonation").putObject("user");

            final ObjectNode commonOptions = restoreOptions.putObject("commonOptions");
            commonOptions.put("overwriteFiles", true);
            commonOptions.put("unconditionalOverwrite", true);
            commonOptions.put("stripLevelType", "PRESERVE_LEVEL");
            commonOptions.put("preserveLevel", 0);
            if (destinationPath != null) {
                commonOptions.put("stripLevelType", "REMOVE_LEVEL");
                commonOptions.put("stripLevel", java.nio.file.Path.of(path).getNameCount() - 1);
            }
            commonOptions.put("isFromBrowseBackup", true);

            final HttpJsonResponse response = executeJsonRequest("POST", "/CreateTask", requestBody);
            return response.isSuccessful() ? extractJobIdsFromJsonString(response.body) : null;
        } catch (final IOException e) {
            LOG.error("Failed to request restoreFullVM commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    public org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result linkVolumeRestore(
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Request request, String destinationHost,
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result saved, String jobId) {
        if (!jobId.matches("[0-9]+")) { throw new CloudRuntimeException("Commvault requires a numeric external restore Job ID"); }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(getJobDetails(jobId));
            String correlation = "ABLESTACK-RESTORE-" + request.jobId + "-" + request.sequence;
            JsonNode original = OBJECT_MAPPER.readTree(getJobDetails(request.artifact.jobId))
                    .path("job").path("jobDetail").path("generalInfo").path("subclient");
            JsonNode candidate = root.path("job").path("jobDetail").path("generalInfo").path("subclient");
            if ((!root.findValuesAsText("description").contains(correlation) && !root.findValuesAsText("jobDescription").contains(correlation))
                    || !original.path("subclientId").asText().matches("[0-9]+")
                    || !original.path("clientId").asText().matches("[0-9]+")
                    || !original.path("subclientId").asText().equals(candidate.path("subclientId").asText())
                    || !original.path("clientId").asText().equals(candidate.path("clientId").asText())) {
                throw new CloudRuntimeException("Commvault restore Job ID does not match the exact persisted source and restore request");
            }
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result probe = new org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result();
            probe.jobId = jobId;
            probe.submittedAt = saved.submittedAt;
            return restoreVolumeArtifact(request, destinationHost, probe);
        } catch (IOException e) { throw new CloudRuntimeException("Unable to verify Commvault restore identity", e); }
    }

    public org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result restoreVolumeArtifact(
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Request request, String destinationHost,
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result saved) {
        boolean submissionAttempted = StringUtils.isNotBlank(saved.jobId) || saved.recoveryOnly;
        try {
            if (StringUtils.isNotBlank(saved.jobId)) {
                String response = getJobDetails(saved.jobId);
                if (StringUtils.isBlank(response)) { return saved; }
                JobStatusResult status = readJobStatus(OBJECT_MAPPER.readTree(response).path("job").path("jobDetail"));
                if (status.isTerminal() && !"Completed".equals(status.getStatus())) {
                    return org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result.failed(saved.jobId,
                            "Commvault volume restore failed: " + saved.jobId + " (" + status.getStatus() + "): " + status.getFailureReason());
                }
                return new org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result(saved.jobId, "Completed".equals(status.getStatus()));
            }
            JsonNode detail = OBJECT_MAPPER.readTree(getJobDetails(request.artifact.jobId)).path("job").path("jobDetail");
            JsonNode general = detail.path("generalInfo");
            JsonNode subclient = general.path("subclient");
            JsonNode company = general.path("company");
            String clientName = subclient.path("clientName").asText();
            String backupsetName = subclient.path("backupsetName").asText();
            String correlation = "ABLESTACK-RESTORE-" + request.jobId + "-" + request.sequence;
            if (saved.recoveryOnly) {
                String recovered = findCorrelatedJob(subclient.path("clientId").asText(), "restore", correlation, saved.submittedAt);
                if (recovered == null) { return null; }
                saved.jobId = recovered;
                return restoreVolumeArtifact(request, destinationHost, saved);
            }
            String destinationId = getClientId(destinationHost);
            if (StringUtils.isBlank(destinationId)) { throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Restore Worker Host has no Commvault client"); }
            String backupsetGuid = getVmBackupSetGuid(clientName, backupsetName);
            String destinationParent = java.nio.file.Path.of(request.destination).getParent().toString();
            submissionAttempted = true;
            String id = restoreFiles(subclient.path("subclientId").asText(), subclient.path("displayName").asText(),
                    backupsetGuid, subclient.path("clientId").asText(), company.path("companyId").asText(),
                    company.path("companyName").asText(), subclient.path("instanceName").asText(), subclient.path("appName").asText(),
                    subclient.path("applicationId").asText(), clientName, subclient.path("backupsetId").asText(), subclient.path("instanceId").asText(),
                    backupsetName, general.path("commcell").path("commCellId").asText(), detail.path("detailInfo").path("endTime").asText(),
                    request.artifact.path, destinationId, destinationHost, destinationParent, correlation);
            if (StringUtils.isBlank(id) || !id.matches("[0-9]+")) { throw new CloudRuntimeException("Commvault restore returned no unique job ID"); }
            return new org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result(id, false);
        } catch (IOException | RuntimeException e) {
            if (!submissionAttempted) { throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException("Commvault restore preflight failed: " + e.getMessage(), e); }
            throw new CloudRuntimeException("Unable to read or submit Commvault volume restore status", e);
        }
    }

    public String restoreFullVM(String subclientId, String displayName, String backupsetGUID, String clientId, String companyId, String companyName, String instanceName,
                                String appName, String applicationId, String clientName, String backupsetId, String instanceId, String backupsetName,
                                String commCellId, String endTime, List<String> paths) {
        return restoreFullVM(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName, appName,
                applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, String.join(",", paths));
    }

    // GET https://<commserveIp>/commandcenter/api/commcell/properties
    // 에이전트 설치 및 CommCell 식별에 필요한 CommCell 정보를 조회하는 API로 없는 경우 null, 있는 경우 commCellEntity 반환
    public String getCommcell() {
        try {
            final HttpResponse response = get("/commcell/properties");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode commCell = root.path("commCellInfo").path("commCellEntity");
            if (commCell.isMissingNode() || commCell.isNull()) {
                LOG.warn("Commvault commcell response did not contain commCellInfo.commCellEntity.");
                return null;
            }
            return commCell.toString();
        } catch (final IOException e) {
            LOG.error("Failed to request getCommcell commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // GET https://<commserveIp>/commandcenter/api/commserv
    // CommServe 버전 정보를 조회하는 API로 없는 경우 null, 있는 경우 버전 문자열 반환
    public String getCvtVersion() {
        try {
            final HttpResponse response = get("/commserv");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(),  StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode csVersionInfo = root.path("csVersionInfo");
            if (!csVersionInfo.isMissingNode() && !csVersionInfo.isNull() && !csVersionInfo.asText().isBlank()) {
                return csVersionInfo.asText();
            }
            LOG.warn("Commvault version response did not contain csVersionInfo.");
        } catch (final IOException e) {
            LOG.error("Failed to request getCvtVersion commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // POST https://<commserveIp>/commandcenter/api/CreateTask
    // commvault 에이전트 설치 API
    public String installAgent(String clientName, String commCellId, String commServeHostName, String userName, String password) {
        try {
            final ObjectNode requestBody = OBJECT_MAPPER.createObjectNode();
            final ObjectNode taskInfo = requestBody.putObject("taskInfo");

            final ObjectNode task = taskInfo.putObject("task");
            task.putObject("taskFlags").put("disabled", false);
            task.put("taskType", "IMMEDIATE");
            task.put("initiatedFrom", "GUI");
            taskInfo.putArray("associations").addObject().put("commCellId", Integer.parseInt(commCellId));

            final ObjectNode subTask = taskInfo.putArray("subTasks").addObject();
            final ObjectNode subTaskInfo = subTask.putObject("subTask");
            subTaskInfo.put("subTaskType", "ADMIN");
            subTaskInfo.put("operationType", "INSTALL_CLIENT");

            final ObjectNode adminOpts = subTask.putObject("options").putObject("adminOpts");
            adminOpts.putObject("updateOption").put("rebootClient", false);
            final ObjectNode clientInstallOption = adminOpts.putObject("clientInstallOption");
            final ObjectNode clientEntity = clientInstallOption.putArray("clientDetails")
                    .addObject().putObject("clientEntity");
            clientEntity.put("clientName", clientName);
            clientEntity.put("commCellId", Integer.parseInt(commCellId));
            clientInstallOption.put("installOSType", "UNIX");
            clientInstallOption.put("discoveryType", "MANUAL");

            final ObjectNode installerOption = clientInstallOption.putObject("installerOption");
            installerOption.put("RemoteClient", false);
            installerOption.put("requestType", "PRE_DECLARE_CLIENT");
            final ObjectNode user = installerOption.putObject("User");
            user.put("userId", 1);
            user.put("userName", "admin");
            installerOption.put("Operationtype", "INSTALL_CLIENT");
            installerOption.put("CommServeHostName", commServeHostName);

            final ObjectNode composition = installerOption.putArray("clientComposition").addObject();
            composition.put("overrideSoftwareCache", false);
            final ObjectNode client = composition.putObject("clientInfo").putObject("client");
            client.put("cvdPort", 0);
            client.put("evmgrcPort", 0);

            final ObjectNode components = composition.putObject("components");
            final ObjectNode componentInfo = components.putArray("componentInfo").addObject();
            componentInfo.put("osType", "Unix");
            componentInfo.put("ComponentId", 1101);
            components.putObject("commonInfo").put("globalFilters", "UseCellLevelPolicy");
            components.putObject("fileSystem").put("configureForLaptopBackups", false);
            composition.put("packageDeliveryOption", "CopyPackage");

            final ObjectNode installFlags = installerOption.putObject("installFlags");
            installFlags.put("install32Base", false);
            installFlags.put("disableOSFirewall", false);
            installFlags.put("addToFirewallExclusion", true);
            installFlags.put("forceReboot", false);
            installFlags.put("killBrowserProcesses", true);
            installFlags.put("ignoreJobsRunning", false);
            installFlags.put("stopOracleServices", false);
            installFlags.put("skipClientsOfCS", false);
            installFlags.put("restoreOnlyAgents", false);
            installFlags.put("overrideClientInfo", true);
            final ObjectNode firewallInstall = installFlags.putObject("firewallInstall");
            firewallInstall.put("enableFirewallConfig", false);
            firewallInstall.put("firewallConnectionType", 0);
            firewallInstall.put("portNumber", 0);

            final ObjectNode clientAuthForJob = clientInstallOption.putObject("clientAuthForJob");
            clientAuthForJob.put("userName", userName);
            clientAuthForJob.put("password", Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
            clientInstallOption.put("reuseADCredentials", false);

            final HttpJsonResponse response = executeJsonRequest("POST", "/CreateTask", requestBody);
            return response.isSuccessful() ? extractJobIdsFromJsonString(response.body) : null;
        } catch (final IOException e) {
            LOG.error("Failed to request installAgent commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return null;
    }

    // GET https://<commserveIP>/commandcenter/api/Job?jobCategory=Active
    // 실행중인 Job 조회 API로, vm의 백업 작업이 실행중인 경우 true 반환
    public boolean getActiveJob(String vmName) {
        if (StringUtils.isBlank(vmName)) {
            return false;
        }

        try {
            final HttpResponse response = get("/Job?jobCategory=Active");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode jobs = root.path("jobs");
            if (!jobs.isArray()) {
                return false;
            }

            for (JsonNode item : jobs) {
                JsonNode jobSummary = item.path("jobSummary");
                if (jobSummary.isMissingNode()) {
                    continue;
                }

                // 11.44 Active Job 응답은 backupSetName을 사용한다.
                // 구 버전/응답 차이에 대비해 backupsetName도 fallback으로 확인한다.
                String backupSetName = jobSummary.path("backupSetName").asText(null);
                if (StringUtils.isBlank(backupSetName)) {
                    backupSetName = jobSummary.path("backupsetName").asText(null);
                }

                if (StringUtils.equals(vmName, backupSetName)) {
                    return true;
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getActiveJob commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    // GET https://<commserveIP>/commandcenter/api/Job?jobCategory=Active
    // 실행중인 Job 조회 API로, 호스트의 에이전트 설치 작업이 실행중인 경우 true 반환
    public boolean getInstallActiveJob(String hostName) {
        if (StringUtils.isBlank(hostName)) {
            return false;
        }
        try {
            final HttpResponse response = get("/Job?jobCategory=Active");
            checkResponseOK(response);
            String jsonString = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ObjectMapper mapper = OBJECT_MAPPER;
            JsonNode root = mapper.readTree(jsonString);
            JsonNode jobs = root.path("jobs");
            if (!jobs.isArray()) {
                return false;
            }
            for (JsonNode item : jobs) {
                JsonNode jobSummary = item.path("jobSummary");
                if (jobSummary.isMissingNode()) {
                    continue;
                }
                if (isInstallClientJobForHost(jobSummary, hostName)) {
                    return true;
                }
            }
        } catch (final IOException e) {
            LOG.error("Failed to request getInstallActiveJob commvault api due to : ", e);
            checkResponseTimeOut(e);
        }
        return false;
    }

    private boolean isInstallClientJobForHost(JsonNode jobSummary, String hostName) {
        if (!StringUtils.equalsIgnoreCase("Install Client", jobSummary.path("jobType").asText(null))) {
            return false;
        }
        return StringUtils.equalsIgnoreCase(hostName, jobSummary.path("destClientName").asText(null)) ||
                StringUtils.equalsIgnoreCase(hostName, jobSummary.path("destinationClient").path("clientName").asText(null)) ||
                StringUtils.equalsIgnoreCase(hostName,jobSummary.path("subclient").path("clientName").asText(null));
    }

    public static String extractJobIdsFromJsonString(String jsonString) {
        try {
            JsonNode jobIds = OBJECT_MAPPER.readTree(jsonString).path("jobIds");
            if (jobIds.isArray() && !jobIds.isEmpty()) {
                return jobIds.get(0).asText(null);
            }
        } catch (IOException e) {
            LOG.error("Failed to parse Commvault jobIds response.", e);
        }
        return null;
    }

    private ArrayNode buildPathsJson(String pathsString) {
        final ArrayNode paths = OBJECT_MAPPER.createArrayNode();
        if (StringUtils.isBlank(pathsString)) {
            return paths;
        }

        for (String rawPath : pathsString.split(",")) {
            final String path = StringUtils.trimToEmpty(rawPath);
            if (StringUtils.isBlank(path)) {
                continue;
            }
            paths.addObject().put("path", path);
        }
        return paths;
    }

    private ArrayNode convertPathToJsonArray(String path) {
        final ArrayNode paths = OBJECT_MAPPER.createArrayNode();
        if (StringUtils.isBlank(path)) {
            return paths;
        }

        for (String rawPath : path.split(",")) {
            final String trimmedPath = StringUtils.trimToEmpty(rawPath);
            if (StringUtils.isNotBlank(trimmedPath)) {
                paths.add(trimmedPath);
            }
        }
        return paths;
    }
}
