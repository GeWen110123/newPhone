package com.phone.module.domain.export;

import com.phone.common.exception.CustomException;
import java.util.*;

public class DataExportRequest {
    public String type="PERSON";
    public List<String> targets=new ArrayList<>();
    public List<String> personTargets=new ArrayList<>(),addressTargets=new ArrayList<>();
    public boolean all;
    public Set<String> contents=new LinkedHashSet<>(List.of("VIDEOS","PERSONAL_INFO","AI_PERSONA","SOCIAL_RELATIONS"));
    public boolean includeImages=true;

    public DataExportRequest normalized() {
        var request=new DataExportRequest();
        request.type=Objects.toString(type,"").trim().toUpperCase(Locale.ROOT);
        if(!Set.of("PERSON","ADDRESS","MIXED").contains(request.type))throw new CustomException("请选择账号导出或地址导出",400);
        request.all=all;request.includeImages=includeImages;
        if(request.type.equals("MIXED")) {
            if(all)throw new CustomException("混合导出请选择具体账号和地址",400);
            request.personTargets=clean(personTargets);request.addressTargets=clean(addressTargets);
            var combined=new LinkedHashSet<>(request.personTargets);combined.addAll(request.addressTargets);request.targets=List.copyOf(combined);
            if(request.personTargets.size()+request.addressTargets.size()>1000)throw new CustomException("请选择不超过 1000 个目标，更多数据请分批导出",400);
        }else request.targets=clean(targets);
        if(!all && request.targets.isEmpty())throw new CustomException("请填写需要导出的账号或地址",400);
        if(request.targets.size()>1000 || request.targets.stream().anyMatch(value->value.length()>255 || value.chars().anyMatch(Character::isISOControl)))
            throw new CustomException("目标格式不正确，多个目标请分行填写；超过 1000 个目标可选择全部导出",400);
        if(all)request.targets=List.of();
        if(contents==null || contents.isEmpty() || !Set.of("VIDEOS","PERSONAL_INFO","AI_PERSONA","SOCIAL_RELATIONS").containsAll(contents))
            throw new CustomException("请至少选择一项导出内容",400);
        request.contents=new LinkedHashSet<>(contents);return request;
    }
    private static List<String> clean(List<String> values) {
        if(values==null)throw new CustomException("请选择导出目标",400);
        return values.stream().filter(Objects::nonNull).map(String::trim).filter(value->!value.isEmpty()).distinct().toList();
    }
    public boolean has(String content){return contents.contains(content);}
}
