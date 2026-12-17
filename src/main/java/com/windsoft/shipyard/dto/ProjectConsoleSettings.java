package com.windsoft.shipyard.dto;

import java.util.*;
import lombok.Data;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 面板工作目录与项目脚本参数的类型化业务快照，实际持久化使用关系表
 */
@Data
public class ProjectConsoleSettings {
    private int version=1;
    private String javaRoot="",pythonRoot="";
    private Map<String,ProjectProfile> projects=new LinkedHashMap<>();
    /** @author xiesong @date 2026-11-17 @description 项目运行参数和脚本配置 */
    @Data
    public static class ProjectProfile {
        private String runtime="CUSTOM",script="",healthUrl="";
        private List<Parameter> parameters=new ArrayList<>();
    }
    /** @author xiesong @date 2026-11-17 @description 具备默认值和敏感标记的环境参数 */
    @Data
    public static class Parameter {
        private String name="",label="",defaultValue="",value;
        private boolean secret,required;
    }
}
