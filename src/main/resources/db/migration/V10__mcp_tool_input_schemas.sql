ALTER TABLE mcp_tool_policies
    ADD COLUMN input_schema JSONB;

UPDATE mcp_tool_policies
SET input_schema = '{
    "type": "object",
    "properties": {
        "customer_id": {"type": "string", "minLength": 1}
    },
    "required": ["customer_id"],
    "additionalProperties": false
}'::jsonb
WHERE tenant_id = 'default-tenant'
  AND mcp_server_name = 'crm-mcp'
  AND tool_name = 'get_customer_profile';

UPDATE mcp_tool_policies
SET input_schema = '{
    "type": "object",
    "properties": {
        "customer_id": {"type": "string", "minLength": 1},
        "amount": {"type": "number", "minimum": 0.01}
    },
    "required": ["customer_id", "amount"],
    "additionalProperties": false
}'::jsonb
WHERE tenant_id = 'default-tenant'
  AND mcp_server_name = 'finance-mcp'
  AND tool_name = 'issue_customer_refund';
