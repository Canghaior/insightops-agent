UPDATE agent_cost_policy
SET daily_token_limit = 5000000,
    daily_cost_limit_cny = 120.000000,
    monthly_token_limit = 80000000,
    monthly_cost_limit_cny = 2000.000000,
    version = version + 1,
    updated_at = now()
WHERE updated_by IS NULL AND version = 1
  AND daily_token_limit = 500000 AND daily_cost_limit_cny = 20.000000
  AND monthly_token_limit = 10000000 AND monthly_cost_limit_cny = 300.000000;
