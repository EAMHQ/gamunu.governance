package com.gamunu.governance.proxy.model;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = false)
public class ChatCompletionEnvelope {

    @JsonProperty("model")
    private String model;

    @JsonProperty("messages")
    private List message;

    @JsonProperty("stream")
    private Boolean stream;

    @JsonProperty("user")
    private String user;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    @JsonSetter
    public void addExtraField(String key,Object value){
        extraFields.put(key,value);
    }

    @JsonGetter
    public Map<String, Object> getExtraFields(){
        return extraFields;
    }

    public String getModel(){
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public List getMessage(){
        return message;
    }

    public void setMessage(List message) {
        this.message = message;
    }

    public Boolean isStreaming() {
        return Boolean.TRUE.equals(stream);
    }

    public void setStream(Boolean stream) {
        this.stream = stream;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public Map<String,Object> toUnifiedMap(){
        Map<String,Object> unified = new LinkedHashMap<>(extraFields);
        if(model != null) unified.put("model",model);
        if(message != null) unified.put("message",message);
        if(stream != null) unified.put("stream",stream);
        if(user!= null) unified.put("user",user);
        return unified;
    }
}
