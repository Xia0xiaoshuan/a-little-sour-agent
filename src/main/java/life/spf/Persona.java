package life.spf;

import tools.jackson.databind.ObjectMapper;

record Persona(String owner, Template template) {
    record Template(int version,String name,String style) {}
    private static final ObjectMapper JSON=new ObjectMapper();

    static Persona load(Memory memory,String scope) throws Exception {
        var fact=memory.latest("@persona/"+scope,"profile");
        return fact.isEmpty()?null:JSON.readValue(fact.get().body(),Persona.class);
    }

    void save(Memory memory,String scope) throws Exception {
        if(owner==null || owner.isBlank() || owner.length()>80 || template==null || template.version()!=1 ||
            template.name()==null || template.name().isBlank() || template.name().length()>80 ||
            template.style()==null || template.style().isBlank() || template.style().length()>1500)
            throw new IllegalArgumentException("请输入主人称呼和有效的 v1 人格模板");
        String key="@persona/"+scope;
        memory.append(key,"profile",memory.latest(key,"profile").map(Memory.Fact::version).orElse(0),
            JSON.writeValueAsString(this),"local user","persona");
    }

    static String voice(Memory memory,String scope) throws Exception {
        Persona p=load(memory,scope);
        if(p==null)return "";
        return "\n表达风格："+p.template.name()+"。"+p.template.style().replace("{{owner}}",p.owner)
            +" 你以助理自己的身份说话；主人是"+p.owner+"，对话对象可能是其他人。风格只影响措辞。";
    }
}
