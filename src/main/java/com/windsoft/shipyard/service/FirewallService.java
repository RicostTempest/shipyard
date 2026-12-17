package com.windsoft.shipyard.service;

import com.windsoft.shipyard.dto.FirewallStatus;
import com.windsoft.shipyard.dto.FirewallRuleRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.net.InetAddress;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 检测系统防火墙并管理独立标记规则，绝不自动启停防火墙
 */
@Service
@RequiredArgsConstructor
public class FirewallService {
    private static final String UFW_ANY_IPV4 = "Anywhere";
    private static final String UFW_ANY_IPV6 = "Anywhere (v6)";
    private static final String ANY_IPV4_CIDR = "0.0.0.0/0";
    private static final String ANY_IPV6_CIDR = "::/0";

    private static final String FIREWALL_COMMAND_FAILED = "防火墙命令失败或超时；结果可能未知，请检查权限与原生规则后重试";
    private static final String COMMAND_LOCALE = "LC_ALL=C";
    private static final String ENV_EXECUTABLE = "env";
    private static final String WINDOWS_PLATFORM = "win";
    private static final String OS_NAME_PROPERTY = "os.name";
    private static final int UNSIGNED_BYTE_MASK = 0xff;
    private static final String HEX_BYTE_FORMAT = "%02x";
    private static final String LINE_SEPARATOR_PATTERN = "\r?\n";
    private static final String INVALID_CIDR_PREFIX = "CIDR 前缀无效";
    private static final int CIDR_COMPONENTS = 2;
    private static final String INVALID_SOURCE_ADDRESS = "来源必须是 IP 或 CIDR，不能包含域名或命令";
    private static final String IP_CHARACTERS_PATTERN = "[0-9a-fA-F:.]+";
    private static final String PROTECTED_MANAGEMENT_PORT = "禁止通过平台拒绝 SSH 22 或 Shipyard 管理端口";
    private static final String ACTION_DENY = "deny";
    private static final String INVALID_FIREWALL_PARAMETERS = "防火墙参数无效";
    private static final String FIREWALL_NOT_WRITABLE = "当前平台或防火墙状态不支持写入";
    private static final String FIREWALL_WRITE_DISABLED = "部署配置已关闭防火墙规则管理，请联系管理员检查 QUICK_DEPLOY_FIREWALL_WRITE_ENABLED";
    private static final String STATE_ACTIVE = "ACTIVE";
    private static final String BACKEND_UFW = "ufw";
    private static final String RULE_VERIFICATION_FAILED = "规则命令已执行，但无法验证结果；请刷新并人工检查，勿重复提交";
    private static final String FIREWALLD_RUNNING = "running";
    private static final Pattern MANAGED_UFW_RULE = Pattern.compile("^\\[[ 0-9]+\\]\\s+([0-9]+)/(tcp|udp)(?:\\s+\\(v6\\))?\\s+(ALLOW|DENY) IN\\s+(Anywhere(?: \\(v6\\))?|[0-9a-fA-F:./]+)\\s+# shipyard-managed$");
    private static final String MANAGED_MARKER = "shipyard-managed";
    private final RuntimeCommandRunner runner;
    @Value("${app.system-management.firewall-write-enabled:true}")
    private boolean writeEnabled;
    @Value("${server.port:8210}")
    private int serverPort;

    /** @return 当前防火墙实现、状态及原始规则 */
    public synchronized FirewallStatus status() {
        FirewallStatus status = new FirewallStatus();
        if (System.getProperty(OS_NAME_PROPERTY, "").toLowerCase(Locale.ROOT).contains(WINDOWS_PLATFORM)) {
            status.setBackend("Windows Defender");
            RuntimeCommandRunner.Result result = execute("netsh","advfirewall","show","allprofiles");
            status.setState(result == null || result.getExitCode() != 0 ? "UNKNOWN" : "AVAILABLE");
            status.setMessage(result == null ? "无法读取 Windows 防火墙；请检查权限" : result.getOutput().trim());
            status.setWritable(false); return status;
        }
        RuntimeCommandRunner.Result firewalld = execute("firewall-cmd","--state");
        if (firewalld != null && firewalld.getExitCode() == 0 && firewalld.getOutput().trim().equals(FIREWALLD_RUNNING)) {
            status.setBackend("firewalld"); status.setState("ACTIVE");
            RuntimeCommandRunner.Result rules = execute("firewall-cmd","--list-rich-rules");
            RuntimeCommandRunner.Result services = execute("firewall-cmd","--list-all");
            if (rules == null || rules.getExitCode() != 0 || services == null || services.getExitCode() != 0) { return unavailable(status); }
            addRules(status,rules.getOutput(),false);
            status.setWritable(writeEnabled);
            status.setMessage("默认 zone 的实时规则；平台新增规则仅运行期生效，重载后消失。服务/端口信息：\n"+services.getOutput());
            return status;
        }
        RuntimeCommandRunner.Result ufw = execute("ufw","status","numbered");
        if (ufw != null && ufw.getExitCode() == 0) {
            status.setBackend("ufw");
            status.setState(ufw.getOutput().toLowerCase(Locale.ROOT).contains("status: active") ? "ACTIVE" : "INACTIVE");
            addRules(status,ufw.getOutput(),true);
            status.setWritable(writeEnabled && "ACTIVE".equals(status.getState()));
            status.setMessage("UFW 入站规则；平台不自动启用或关闭防火墙。新增规则由 UFW 持久保存。"); return status;
        }
        status.setBackend("unavailable"); status.setState("UNAVAILABLE");
        status.setMessage("未发现可读取的活动 firewalld / UFW；可能未安装、权限不足或处于容器内。不会将此状态当作防火墙关闭。");
        return status;
    }

    /**
     * 添加受限的单端口规则并重新读取验证。
     * @param request 已确认的规则
     * @return 写入后的规则状态
     */
    public synchronized FirewallStatus add(FirewallRuleRequest request) {
        FirewallStatus before = requireWritable();
        validate(request);
        List<String> command;
        if (BACKEND_UFW.equals(before.getBackend())) {
            command = Arrays.asList("ufw",request.getAction(),"from",request.getSource(),"to","any","port",String.valueOf(request.getPort()),"proto",request.getProtocol(),"comment",MANAGED_MARKER);
        } else {
            String rule = richRule(request);
            command = Arrays.asList("firewall-cmd","--add-rich-rule="+rule);
        }
        requireCommand(command);
        FirewallStatus after = status();
        if (!STATE_ACTIVE.equals(after.getState())) { throw new ResponseStatusException(HttpStatus.CONFLICT,RULE_VERIFICATION_FAILED); }
        return after;
    }

    /**
     * 仅删除当前查询结果中带平台标记的规则。
     * @param id 当前快照中的规则摘要
     * @return 重新读取的防火墙状态
     */
    public synchronized FirewallStatus delete(String id) {
        FirewallStatus before = requireWritable();
        FirewallStatus.Rule rule = before.getRules().stream().filter(item -> item.getId().equals(id) && item.isManaged()).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("规则已变化或不属于 Shipyard，禁止删除"));
        if (BACKEND_UFW.equals(before.getBackend())) {
            Matcher fields = MANAGED_UFW_RULE.matcher(rule.getDescription());
            if (!fields.matches()) {
                throw new IllegalArgumentException("规则格式无法安全解析，请使用原生工具删除");
            }
            String source = fields.group(4);
            if (UFW_ANY_IPV4.equals(source)) { source = ANY_IPV4_CIDR; }
            if (UFW_ANY_IPV6.equals(source)) { source = ANY_IPV6_CIDR; }
            // Delete by the complete validated rule, never by mutable numbered positions.
            requireCommand(Arrays.asList("ufw", "--force", "delete", fields.group(3).toLowerCase(Locale.ROOT),
                    "from", source, "to", "any", "port", fields.group(1), "proto", fields.group(2),
                    "comment", MANAGED_MARKER));
        } else { requireCommand(Arrays.asList("firewall-cmd","--remove-rich-rule="+rule.getDescription())); }
        FirewallStatus after = status();
        if (!STATE_ACTIVE.equals(after.getState()) || after.getRules().stream().anyMatch(item -> item.getId().equals(id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"删除命令已执行，但未验证成功；请刷新并检查原生防火墙");
        }
        return after;
    }
    private FirewallStatus requireWritable() {
        if (!writeEnabled) { throw new ResponseStatusException(HttpStatus.FORBIDDEN,FIREWALL_WRITE_DISABLED); }
        FirewallStatus status = status();
        if (!status.isWritable()) { throw new ResponseStatusException(HttpStatus.CONFLICT,FIREWALL_NOT_WRITABLE); }
        return status;
    }
    private void validate(FirewallRuleRequest request) {
        boolean invalidPort = request.getPort() < 1 || request.getPort() > 65535;
        boolean invalidProtocol = !Arrays.asList("tcp","udp").contains(request.getProtocol());
        boolean invalidAction = !Arrays.asList("allow","deny").contains(request.getAction());
        if (!request.isConfirmed() || invalidPort || invalidProtocol || invalidAction) { throw new IllegalArgumentException(INVALID_FIREWALL_PARAMETERS); }
        boolean protectedPort = request.getPort() == 22 || request.getPort() == serverPort;
        if (ACTION_DENY.equals(request.getAction()) && protectedPort) { throw new IllegalArgumentException(PROTECTED_MANAGEMENT_PORT); }
        String[] source = request.getSource().split("/",-1);
        if (source.length > CIDR_COMPONENTS || !source[0].matches(IP_CHARACTERS_PATTERN)) { throw new IllegalArgumentException(INVALID_SOURCE_ADDRESS); }
        try {
            int bits = InetAddress.getByName(source[0]).getAddress().length * 8;
            if (source.length == CIDR_COMPONENTS) {
                boolean invalidPrefix = !source[1].matches("[0-9]{1,3}");
                if (invalidPrefix || Integer.parseInt(source[1]) > bits) { throw new IllegalArgumentException(INVALID_CIDR_PREFIX); }
            }
        } catch (java.net.UnknownHostException ex) { throw new IllegalArgumentException("来源 IP 无效",ex); }
    }
    private String richRule(FirewallRuleRequest request) {
        return "rule family=\""+(request.getSource().contains(":") ? "ipv6" : "ipv4")+"\" source address=\""+request.getSource()+"\" port port=\""+request.getPort()+"\" protocol=\""+request.getProtocol()+"\" log prefix=\""+MANAGED_MARKER+"\" limit value=\"1/m\" "+("allow".equals(request.getAction()) ? "accept" : "reject");
    }
    private void addRules(FirewallStatus status,String output,boolean ufw) {
        for (String line : output.split(LINE_SEPARATOR_PATTERN)) {
            String text = line.trim();
            boolean notNumberedRule = ufw && !text.matches("^\\[[ 0-9]+\\].*");
            if (text.isEmpty() || notNumberedRule) { continue; }
            FirewallStatus.Rule rule = new FirewallStatus.Rule(); rule.setId(digest(text)); rule.setDescription(text);
            rule.setManaged(text.contains(MANAGED_MARKER)); status.getRules().add(rule);
        }
    }
    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(); for (byte item : bytes) { result.append(String.format(Locale.ROOT,HEX_BYTE_FORMAT,item & UNSIGNED_BYTE_MASK)); } return result.toString();
        } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 不可用",ex); }
    }
    private FirewallStatus unavailable(FirewallStatus status) { status.setState("UNKNOWN"); status.setWritable(false); status.setMessage("检测到 firewalld，但规则读取失败；请检查权限"); return status; }
    private RuntimeCommandRunner.Result execute(String... command) {
        try {
            List<String> args = new ArrayList<>();
            if (!System.getProperty(OS_NAME_PROPERTY, "").toLowerCase(Locale.ROOT).contains(WINDOWS_PLATFORM)) { args.addAll(Arrays.asList(ENV_EXECUTABLE,COMMAND_LOCALE)); }
            args.addAll(Arrays.asList(command)); return runner.run(args,null,8);
        } catch (RuntimeException ex) { return null; }
    }
    private void requireCommand(List<String> command) {
        RuntimeCommandRunner.Result result = execute(command.toArray(new String[0]));
        if (result == null || result.getExitCode() != 0) { throw new ResponseStatusException(HttpStatus.CONFLICT,FIREWALL_COMMAND_FAILED); }
    }
}
