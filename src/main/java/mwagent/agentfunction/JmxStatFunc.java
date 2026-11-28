package mwagent.agentfunction;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.logging.Level;

import javax.management.MBeanServerConnection;
import javax.management.MBeanServerInvocationHandler;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.naming.Context;
import javax.naming.InitialContext;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import mwagent.common.Common;
import static mwagent.common.Config.getConfig;
import mwagent.vo.CommandVO;
import mwagent.vo.ResultVO;

/**
 * Collects JMX statistics from a JEUS server.
 *
 * Note: This function uses 'target_file_path' to pass a JSON string of DAS JMX parameters,
 * and optional 'additional_params' to pass per-server JMX provider URLs ("targets") for JVM uptime collection.
 *
 * Expected JSON Fields (passed via target_file_path):
 * - jmx_url: (String) JMX provider URL (e.g., "service:jmx:rmi:///jndi/jeus://host:port/ManagementServer").
 * - jmx_username: (String) JMX login username.
 * - jmx_password: (String) JMX login password.
 * - jmx_target: (String) JEUS target name.
 * - jmx_domain: (String) JEUS domain name.
 *
 * Optional JSON Fields (passed via additional_params):
 * - targets: (Array of single-entry Objects) [{"RAY_MS11":"127.0.0.1:10110"}, ...]
 */
public class JmxStatFunc implements AgentFunc {

    @Override
    @SuppressWarnings("unchecked")
    public ArrayList<ResultVO> exeCommand(CommandVO command) throws IOException {

        getConfig().getLogger().info("JmxStatFunc is starting.");
        String params = command.getTargetFilePath();

        String jmx_url = "";
        String jmx_username = "";
        String jmx_password = "";
        String jmx_target = "";
        String jmx_domain = "";
        InitialContext ctx = null;
        JMXConnector connector = null;

        ResultVO rv = new ResultVO();
        rv.setOk(false);

        try {
            JSONParser jsonPar = new JSONParser();
            JSONObject jsonObj = (JSONObject) jsonPar.parse(params);

            jmx_url = (String) jsonObj.get("jmx_url");
            jmx_username = (String) jsonObj.get("jmx_username");
            jmx_password = (String) jsonObj.get("jmx_password");
            jmx_target = (String) jsonObj.get("jmx_target");
            jmx_domain = (String) jsonObj.get("jmx_domain");

        } catch (Exception e) {
            getConfig().getLogger().severe(e.getMessage());
            rv.setResult("params parsing error");
            return Common.makeOneResultArray(rv, command);
        }

        // jmx_target goes into a JNDI name and, with jmx_domain, into an ObjectName; allow plain names only
        if (!isValidJmxName(jmx_target) || !isValidJmxName(jmx_domain)) {
            getConfig().getLogger().severe("Security: Invalid jmx_target or jmx_domain");
            rv.setResult("Error:SecurityException - Invalid jmx_target or jmx_domain");
            return Common.makeOneResultArray(rv, command);
        }

        Map<String, String> targetMap = parseTargets(command);

        try {
            // 1) JEUS 환경 설정
            Hashtable<String, String> env = new Hashtable<String, String>();
            env.put(Context.INITIAL_CONTEXT_FACTORY, "jeus.jndi.JNSContextFactory");
            env.put(Context.PROVIDER_URL, jmx_url);
            env.put(Context.SECURITY_PRINCIPAL, jmx_username);
            env.put(Context.SECURITY_CREDENTIALS, jmx_password);

            ctx = new InitialContext(env);

            for (Entry<?, ?> a : ctx.getEnvironment().entrySet()) {
                // never log the JMX password
                Object value = Context.SECURITY_CREDENTIALS.equals(a.getKey()) ? "***" : a.getValue();
                getConfig().getLogger().fine("ctx 2 : " + a.getKey() + ":" + value);
            }

            connector = (JMXConnector) ctx.lookup("mgmt/rmbs/" + jmx_target);
            MBeanServerConnection mbeanServer = connector.getMBeanServerConnection();

            ObjectName objectName = new ObjectName(
                    "JEUS:j2eeType=J2EEDomain,JMXManager=" + jmx_target + ",name=" + jmx_domain);

            // =============================
            // 2) Reflection 으로 J2EEDomainMBean 로딩
            //    (import jeus.management.j2ee.J2EEDomainMBean 제거)
            // =============================
            Class<?> domainMBeanClass = Class.forName("jeus.management.j2ee.J2EEDomainMBean");

            // 3) Proxy 생성 시, Class<?> 객체 사용
            Object domainMBeanProxy = MBeanServerInvocationHandler.newProxyInstance(
                    mbeanServer,
                    objectName,
                    domainMBeanClass,
                    false
            );

            // 4) Reflection으로 메서드 가져오기
            //    - List<String> getServerListFromDescriptor()
            //    - String getServerState(String serverName)
            //    메서드 시그니처를 찾아서 invoke
            Method getServerListMethod = domainMBeanClass.getMethod("getServerListFromDescriptor");
            Method getServerStateMethod = domainMBeanClass.getMethod("getServerState", String.class);

            // 5) getServerListFromDescriptor() 호출
            Object resultObj = getServerListMethod.invoke(domainMBeanProxy);

            List<String> servers = (List<String>) resultObj;

            // 6) 결과 JSON 작성
            JSONArray severArray = new JSONArray();

            for (String s : servers) {
                JSONObject serverObj = new JSONObject();
                serverObj.put("server_name", s);

                // getServerState(serverName) 호출
                String state = (String) getServerStateMethod.invoke(domainMBeanProxy, s);
                serverObj.put("status", state);

                // 7) additional_params 의 targets 에 매핑되어 있고 RUNNING 상태인 경우 개별 서버 JVMStats 에서 uptime 조회
                String providerUrl = targetMap.get(s);
                if (shouldFetchUptime(s, state, providerUrl)) {
                    InitialContext serverCtx = null;
                    JMXConnector serverConnector = null;
                    try {
                        Hashtable<String, String> serverEnv = new Hashtable<String, String>();
                        serverEnv.put(Context.INITIAL_CONTEXT_FACTORY, "jeus.jndi.JNSContextFactory");
                        serverEnv.put(Context.PROVIDER_URL, providerUrl);
                        serverEnv.put(Context.SECURITY_PRINCIPAL, jmx_username);
                        serverEnv.put(Context.SECURITY_CREDENTIALS, jmx_password);

                        serverCtx = new InitialContext(serverEnv);
                        serverConnector = (JMXConnector) serverCtx.lookup("mgmt/rmbs/" + s);
                        MBeanServerConnection serverMBeanServer = serverConnector.getMBeanServerConnection();

                        ObjectName jvmMBeanName = new ObjectName(
                                "JEUS:j2eeType=JVM,JMXManager=" + s + ",J2EEServer=" + s + ",name=" + s);
                        Object stats = serverMBeanServer.getAttribute(jvmMBeanName, "stats");
                        Long uptime = extractUptimeCount(stats);
                        if (uptime != null) {
                            serverObj.put("uptime", uptime);
                        }
                    } catch (Exception e) {
                        getConfig().getLogger().log(Level.WARNING,
                                "Failed to get uptime for server " + s + " (" + providerUrl + "): " + e.getMessage(), e);
                    } finally {
                        closeQuietly(serverConnector, serverCtx);
                    }
                }

                severArray.add(serverObj);
            }

            String resultJson = severArray.toJSONString();
            rv.setResult(resultJson);
            rv.setObjectAggregationKey(getConfig().getAgent_id() + "__" + jmx_domain);
            rv.setOk(true);

        } catch (javax.naming.ServiceUnavailableException e) {
            getConfig().getLogger().log(Level.WARNING, e.getMessage(), e);
            rv.setResult("jmx connection error : " + jmx_url);
        } catch (Exception e) {
            getConfig().getLogger().log(Level.WARNING, e.getMessage(), e);
            rv.setResult("jmx error");
        } finally {
            closeQuietly(connector, ctx);
        }

        return Common.makeOneResultArray(rv, command);
    }

    /**
     * Parses additional_params of form {"targets":[{"RAY_MS11":"127.0.0.1:10110"}, ...]}
     * into a serverName -> providerUrl map. Returns an empty map if absent or invalid.
     */
    static Map<String, String> parseTargets(CommandVO command) {
        if (command == null) {
            return Collections.emptyMap();
        }
        String raw = command.getAdditionalParams();
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        JSONObject json = command.getAdditionalParamsJson();
        if (json == null) {
            logWarning("JmxStatFunc: Failed to parse additional_params as JSON object");
            return Collections.emptyMap();
        }
        return parseTargets(json);
    }

    static Map<String, String> parseTargets(JSONObject additionalParamsJson) {
        if (additionalParamsJson == null) {
            return Collections.emptyMap();
        }
        Object targetsObj = additionalParamsJson.get("targets");
        if (targetsObj == null) {
            return Collections.emptyMap();
        }
        if (!(targetsObj instanceof JSONArray)) {
            logWarning("JmxStatFunc: 'targets' in additional_params is not a JSONArray");
            return Collections.emptyMap();
        }

        JSONArray targetsArray = (JSONArray) targetsObj;
        Map<String, String> targetMap = new LinkedHashMap<String, String>();
        for (Object item : targetsArray) {
            if (!(item instanceof JSONObject)) {
                logWarning("JmxStatFunc: Element in 'targets' is not a JSONObject");
                continue;
            }
            JSONObject targetEntry = (JSONObject) item;
            for (Entry<?, ?> entry : ((Map<?, ?>) targetEntry).entrySet()) {
                Object keyObj = entry.getKey();
                Object valObj = entry.getValue();
                if (keyObj == null || valObj == null) {
                    continue;
                }
                String serverName = String.valueOf(keyObj).trim();
                String providerUrl = String.valueOf(valObj).trim();
                if (!serverName.isEmpty() && !providerUrl.isEmpty()) {
                    targetMap.put(serverName, providerUrl);
                }
            }
        }
        return targetMap;
    }

    /**
     * Checks whether uptime should be queried for the given server.
     */
    static boolean shouldFetchUptime(String serverName, String state, String providerUrl) {
        if (!"RUNNING".equals(state)) {
            return false;
        }
        if (providerUrl == null || providerUrl.trim().isEmpty()) {
            return false;
        }
        if (!isValidJmxName(serverName)) {
            logWarning("Security: Invalid server name for JMX uptime lookup: " + serverName);
            return false;
        }
        return true;
    }

    private static void logWarning(String message) {
        java.util.logging.Logger logger = getConfig().getLogger();
        if (logger != null) {
            logger.warning(message);
        }
    }

    /**
     * Reflectively invokes stats.getUpTime().getCount() on a JEUS JVMStats instance
     * so that compile-time dependency on jeus.* / javax.management.j2ee.* is not required.
     */
    static Long extractUptimeCount(Object stats) throws ReflectiveOperationException {
        if (stats == null) {
            return null;
        }
        Method getUpTimeMethod = stats.getClass().getMethod("getUpTime");
        Object upTimeStat = getUpTimeMethod.invoke(stats);
        if (upTimeStat == null) {
            return null;
        }
        Method getCountMethod = upTimeStat.getClass().getMethod("getCount");
        Object countObj = getCountMethod.invoke(upTimeStat);
        if (countObj instanceof Number) {
            return Long.valueOf(((Number) countObj).longValue());
        }
        return null;
    }

    static void closeQuietly(JMXConnector connector, Context ctx) {
        if (connector != null) {
            try {
                connector.close();
            } catch (Exception e) {
                logFine("Failed to close JMXConnector: " + e.getMessage());
            }
        }
        if (ctx != null) {
            try {
                ctx.close();
            } catch (Exception e) {
                logFine("Failed to close InitialContext: " + e.getMessage());
            }
        }
    }

    private static void logFine(String message) {
        java.util.logging.Logger logger = getConfig().getLogger();
        if (logger != null) {
            logger.fine(message);
        }
    }

    // JEUS server / domain names: letters, digits, "_", "-", "."
    static boolean isValidJmxName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.-]+");
    }
}
