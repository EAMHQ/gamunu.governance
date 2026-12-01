// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy.model;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = false)
public class ChatCompletionEnvelope {

    @JsonProperty("model")
    private String model;

    @JsonProperty("messages")
    private List<?> messages;

    @JsonProperty("stream")
    private Boolean stream;

    @JsonProperty("user")
    private String user;

    private final Map<String, Object> extraFields = new LinkedHashMap<>();

    @JsonAnySetter
    public void addExtraField(String key, Object value) {
        extraFields.put(key,value);
    }

    @JsonAnyGetter
    public Map<String, Object> getExtraFields(){
        return extraFields;
    }

    public String getModel(){
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public List<?> getMessages(){
        return messages;
    }

    public void setMessages(List<?> messages) {
        this.messages = messages;
    }

    @Deprecated
    public List<?> getMessage(){
        return messages;
    }

    @Deprecated
    public void setMessage(List<?> messages) {
        this.messages = messages;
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
        if(messages != null) unified.put("messages", messages);
        if(stream != null) unified.put("stream",stream);
        if(user!= null) unified.put("user",user);
        return unified;
    }
}
