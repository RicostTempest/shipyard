/**
 * @author xiesong
 * @date 2026-11-18
 * @description 项目级 Nacos 环境变量模板，仅补充缺失项，不携带环境凭据
 */
export interface ProjectParameter {
  name: string;
  label: string;
  defaultValue: string;
  value?: string | null;
  secret: boolean;
  required: boolean;
}

export function addNacosParameters(
  parameters: ProjectParameter[],
  projectCode: string,
): ProjectParameter[] {
  const definitions: [string, string, string, boolean, boolean][] = [
    ["APP_NAME", "应用名称", projectCode, false, true],
    [
      "OMNI_BOOTSTRAP_FILE",
      "制品内 Nacos 引导文件",
      "config/bootstrap.yml",
      false,
      true,
    ],
    [
      "OMNI_CONFIG_FILE",
      "制品内服务配置",
      "config/application.yml",
      false,
      true,
    ],
    ["NACOS_TRANSPORT", "Nacos 连接方式（http / grpc）", "http", false, true],
    ["NACOS_CONFIG_ENABLE", "启动时拉取云端配置", "true", false, true],
    ["NACOS_ENABLED", "启用 Nacos 服务发现", "true", false, true],
    ["NACOS_REGISTER", "注册服务（只拉配置可设 false）", "true", false, true],
    ["NACOS_SERVER_ADDR", "Nacos 地址（host:port）", "", false, true],
    ["NACOS_NAMESPACE", "命名空间 ID（空为 public）", "", false, false],
    ["NACOS_GROUP", "配置和注册分组", "DEFAULT_GROUP", false, true],
    ["NACOS_DATA_ID", "配置 Data ID", projectCode, false, true],
    ["NACOS_FILE_EXTENSION", "配置格式", "yml", false, true],
    ["NACOS_AUTH_USER", "认证用户名（按服务端要求填写）", "", false, false],
    ["NACOS_AUTH_PWD", "认证密码（按服务端要求填写）", "", true, false],
    ["WORK_IP", "注册的服务器可达 IP", "", false, false],
    ["WORK_PORT", "注册的服务器端口", "", false, false],
  ];
  const existing = new Set(parameters.map((p) => p.name));
  return [
    ...parameters,
    ...definitions
      .filter(([name]) => !existing.has(name))
      .map(([name, label, defaultValue, secret, required]) => ({
        name,
        label,
        defaultValue,
        value: null,
        secret,
        required,
      })),
  ];
}
