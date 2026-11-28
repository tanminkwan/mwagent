package mwagent.agentfunction;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.logging.Logger;

import javax.management.remote.JMXConnector;
import javax.naming.Context;
import javax.naming.NamingException;

import mwagent.common.Config;
import mwagent.common.Version;
import mwagent.vo.CommandVO;
import mwagent.vo.ResultVO;

import org.json.simple.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * JmxStatFunc 테스트 - JNDI 이름 / ObjectName 검증, targets 파싱, Reflection uptime 추출, 자원 정리
 */
class JmxStatFuncTest {

    @BeforeEach
    void setUpLogger() {
        Logger silent = Logger.getAnonymousLogger();
        silent.setUseParentHandlers(false);
        Config.getConfig().setLogger(silent);
    }

    @Test
    void version_ShouldBeUpdatedTo_0000_0011_0001() {
        assertThat(Version.VERSION).isEqualTo("0000.0011.0001");
    }

    @Test
    void exeCommand_WithInvalidJsonParams_ShouldReturnParamsParsingError() throws Exception {
        CommandVO cmd = new CommandVO();
        cmd.setTargetFilePath("{not-json");

        ArrayList<ResultVO> results = new JmxStatFunc().exeCommand(cmd);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).isOk()).isFalse();
        assertThat(results.get(0).getResult()).isEqualTo("params parsing error");
    }

    @Test
    void exeCommand_WithInvalidJmxTargetOrDomain_ShouldReturnSecurityException() throws Exception {
        CommandVO cmd = new CommandVO();
        cmd.setTargetFilePath("{\"jmx_url\":\"127.0.0.1:9736\",\"jmx_username\":\"u\",\"jmx_password\":\"p\","
                + "\"jmx_target\":\"../evil\",\"jmx_domain\":\"jeus_domain\"}");

        ArrayList<ResultVO> results = new JmxStatFunc().exeCommand(cmd);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).isOk()).isFalse();
        assertThat(results.get(0).getResult()).contains("SecurityException");
    }

    // Stub classes simulating jeus.management.j2ee.statistics.JVMStats & CountStatistic
    public static class StubCountStatistic {
        private final long count;

        public StubCountStatistic(long count) {
            this.count = count;
        }

        public long getCount() {
            return count;
        }
    }

    public static class StubJVMStats {
        private final StubCountStatistic upTime;

        public StubJVMStats(StubCountStatistic upTime) {
            this.upTime = upTime;
        }

        public StubCountStatistic getUpTime() {
            return upTime;
        }
    }

    public static class NonNumberCountStatistic {
        public String getCount() {
            return "not-a-number";
        }
    }

    public static class NonNumberJVMStats {
        public NonNumberCountStatistic getUpTime() {
            return new NonNumberCountStatistic();
        }
    }

    @Test
    void isValidJmxName_WithPlainNames_ShouldReturnTrue() {
        assertThat(JmxStatFunc.isValidJmxName("adminServer")).isTrue();
        assertThat(JmxStatFunc.isValidJmxName("jeus_domain")).isTrue();
        assertThat(JmxStatFunc.isValidJmxName("server-1.a")).isTrue();
        assertThat(JmxStatFunc.isValidJmxName("RAY_MS11")).isTrue();
    }

    @Test
    void isValidJmxName_WithInjection_ShouldReturnFalse() {
        assertThat(JmxStatFunc.isValidJmxName("../other")).isFalse();
        assertThat(JmxStatFunc.isValidJmxName("a,name=*")).isFalse();
        assertThat(JmxStatFunc.isValidJmxName("ldap://evil/x")).isFalse();
        assertThat(JmxStatFunc.isValidJmxName("")).isFalse();
        assertThat(JmxStatFunc.isValidJmxName(null)).isFalse();
    }

    @Test
    void parseTargets_WithValidTargets_ShouldReturnServerToUrlMap() {
        CommandVO cmd = new CommandVO();
        cmd.setAdditionalParams("{\"targets\":[{\"RAY_MS11\":\"127.0.0.1:10110\"},{\"RAY_MS12\":\"127.0.0.1:10120\"}]}");

        Map<String, String> targets = JmxStatFunc.parseTargets(cmd);

        assertThat(targets)
                .hasSize(2)
                .containsEntry("RAY_MS11", "127.0.0.1:10110")
                .containsEntry("RAY_MS12", "127.0.0.1:10120");
    }

    @Test
    void parseTargets_WithNullOrEmptyAdditionalParams_ShouldReturnEmptyMap() {
        assertThat(JmxStatFunc.parseTargets((CommandVO) null)).isEmpty();
        assertThat(JmxStatFunc.parseTargets((JSONObject) null)).isEmpty();

        CommandVO cmdNull = new CommandVO();
        assertThat(JmxStatFunc.parseTargets(cmdNull)).isEmpty();

        CommandVO cmdEmpty = new CommandVO();
        cmdEmpty.setAdditionalParams("   ");
        assertThat(JmxStatFunc.parseTargets(cmdEmpty)).isEmpty();

        CommandVO cmdEmptyJson = new CommandVO();
        cmdEmptyJson.setAdditionalParams("{}");
        assertThat(JmxStatFunc.parseTargets(cmdEmptyJson)).isEmpty();
    }

    @Test
    void parseTargets_WithInvalidJsonOrMalformedTargets_ShouldSkipInvalidAndNotThrow() {
        CommandVO cmdInvalidJson = new CommandVO();
        cmdInvalidJson.setAdditionalParams("{invalid");
        assertThat(JmxStatFunc.parseTargets(cmdInvalidJson)).isEmpty();

        CommandVO cmdTargetsNotArray = new CommandVO();
        cmdTargetsNotArray.setAdditionalParams("{\"targets\":\"127.0.0.1:10110\"}");
        assertThat(JmxStatFunc.parseTargets(cmdTargetsNotArray)).isEmpty();

        CommandVO cmdMixedElements = new CommandVO();
        cmdMixedElements.setAdditionalParams(
                "{\"targets\":[\"notAnObject\",{\"RAY_MS11\":\"127.0.0.1:10110\"},{\"EMPTY_URL\":\"  \"},{\"NULL_VAL\":null}]}");
        assertThat(JmxStatFunc.parseTargets(cmdMixedElements))
                .hasSize(1)
                .containsEntry("RAY_MS11", "127.0.0.1:10110");
    }

    @Test
    void shouldFetchUptime_ChecksStateUrlAndValidServerName() {
        assertThat(JmxStatFunc.shouldFetchUptime("RAY_MS11", "RUNNING", "127.0.0.1:10110")).isTrue();
        assertThat(JmxStatFunc.shouldFetchUptime("RAY_MS11", "SHUTDOWN", "127.0.0.1:10110")).isFalse();
        assertThat(JmxStatFunc.shouldFetchUptime("RAY_MS11", "RUNNING", null)).isFalse();
        assertThat(JmxStatFunc.shouldFetchUptime("RAY_MS11", "RUNNING", "  ")).isFalse();
        assertThat(JmxStatFunc.shouldFetchUptime("../evil", "RUNNING", "127.0.0.1:10110")).isFalse();
    }

    @Test
    void extractUptimeCount_ShouldInvokeGetUpTimeAndGetCountViaReflection() throws Exception {
        StubJVMStats stats = new StubJVMStats(new StubCountStatistic(86400123L));
        assertThat(JmxStatFunc.extractUptimeCount(stats)).isEqualTo(86400123L);

        assertThat(JmxStatFunc.extractUptimeCount(null)).isNull();
        assertThat(JmxStatFunc.extractUptimeCount(new StubJVMStats(null))).isNull();
        assertThat(JmxStatFunc.extractUptimeCount(new NonNumberJVMStats())).isNull();
    }

    @Test
    void closeQuietly_ShouldCloseConnectorAndContextSafelyEvenOnExceptions() throws Exception {
        JMXConnector connector = mock(JMXConnector.class);
        Context ctx = mock(Context.class);
        doThrow(new IOException("close error")).when(connector).close();
        doThrow(new NamingException("ctx close error")).when(ctx).close();

        assertThatCode(() -> JmxStatFunc.closeQuietly(connector, ctx)).doesNotThrowAnyException();
        assertThatCode(() -> JmxStatFunc.closeQuietly(null, null)).doesNotThrowAnyException();

        verify(connector).close();
        verify(ctx).close();
    }
}
