--liquibase formatted sql
--changeset trader:1
create table settings(id int primary key, running boolean not null, next_update bigint not null);
insert into settings values (1,false,0);
create table portfolios(id text primary key, state jsonb not null);
create table history(portfolio text references portfolios, at_time timestamptz default now(), equity numeric not null);
create table decisions(id bigserial primary key, portfolio text references portfolios, at_time timestamptz default now(), model text not null, tokens int, verdict text not null, details jsonb);
create table orders(id uuid primary key, portfolio text references portfolios, candle bigint not null, side text not null, quantity numeric not null, status text not null, at_time timestamptz default now(), unique(portfolio,candle));
create table trades(order_id uuid primary key references orders, at_time timestamptz default now(), quantity numeric not null, price numeric not null, commission numeric not null);
create index decisions_time on decisions(at_time);

--changeset trader:2
alter table settings add column config jsonb;
create unique index one_pending on orders(portfolio) where status='PENDING';

--changeset trader:3
alter table settings add column cycle_notifications boolean not null default true;
create table trading_cycles (
  id bigserial primary key,
  started_at timestamptz not null,
  next_at timestamptz,
  results jsonb not null,
  has_errors boolean not null
);

--changeset trader:4
alter table trading_cycles add column finished_at timestamptz;
alter table trading_cycles alter column finished_at set default clock_timestamp();

--changeset trader:5
alter table decisions
  add column purpose text not null default 'TRADING' check (purpose in ('TRADING','RESEARCH')),
  add column reserved int not null default 1536 check (reserved > 0),
  add column mode_id text,
  add column agent_role text,
  add column snapshot_id uuid;
alter table settings add column owner_id uuid, add column generation bigint not null default 0;
alter table portfolios add column mode_id text, add column revision bigint not null default 0;
alter table orders
  drop constraint orders_portfolio_candle_key,
  add constraint one_side_per_candle unique(portfolio,candle,side),
  add column action text generated always as
    (case side when 'BUY' then 'OPEN_LONG' when 'SELL' then 'CLOSE' end) stored,
  add column plan_id uuid,
  add column strategy_version text,
  add column snapshot_id uuid,
  add column analysis_price numeric,
  add column execution_quote numeric;

--changeset trader:6
-- orders.id doubles as the durable idempotency key. Existing UUIDs remain unchanged.
alter table orders drop constraint one_side_per_candle,
  add column valid_until timestamptz,
  add column submitted_by uuid;

--changeset trader:7
create table strategy_versions (
  strategy_id text not null,
  version int not null check (version > 0),
  definition jsonb not null,
  admission text not null default 'RESEARCH_ONLY'
    check (admission in ('RESEARCH_ONLY','BLOCKED','APPROVED')),
  primary key (strategy_id,version)
);
create table research_datasets (
  digest text primary key,
  symbol text not null,
  timeframe text not null,
  source text not null,
  bars jsonb not null check (jsonb_array_length(bars) between 1 and 5000)
);
create table research_hypotheses (
  id uuid primary key,
  hypothesis text not null check (length(hypothesis) between 1 and 500),
  review_status text not null default 'UNREVIEWED'
    check (review_status in ('UNREVIEWED','REJECTED','VALIDATED')),
  created_at timestamptz not null default now()
);
create table backtest_results (
  id bigserial primary key,
  hypothesis_id uuid not null references research_hypotheses,
  dataset text not null references research_datasets,
  strategy_id text not null,
  version int not null,
  parameters jsonb not null,
  metrics jsonb not null,
  windows jsonb not null,
  trades jsonb not null,
  review_status text not null default 'UNREVIEWED'
    check (review_status in ('UNREVIEWED','REJECTED','VALIDATED')),
  foreign key (strategy_id,version) references strategy_versions
);

--changeset trader:8
create table agent_memory (
  snapshot uuid not null,
  role text not null,
  model text not null,
  prompt_version int not null,
  skills jsonb not null,
  facts jsonb not null,
  generation bigint not null,
  started timestamptz not null default clock_timestamp(),
  available timestamptz,
  expires timestamptz not null,
  trust text not null default 'PENDING'
    check (trust in ('PENDING','INTERPRETATION','HYPOTHESIS','REJECTED')),
  result jsonb,
  reason text,
  primary key(snapshot,role)
);
create index agent_recent on agent_memory(role,started desc);
create table agent_experiments (
  snapshot uuid not null,
  role text not null default 'RESEARCHER' check(role='RESEARCHER'),
  hypothesis uuid primary key references research_hypotheses,
  foreign key(snapshot,role) references agent_memory
);
create sequence shadow_version;
create table shadow_plans (
  id uuid not null,
  version bigint not null unique,
  snapshot uuid not null unique,
  generation bigint not null,
  plan jsonb not null,
  state text not null check(state in ('DRAFT','REVIEW','APPROVED','ACTIVE','TRIGGERED',
    'EXECUTED','REJECTED','EXPIRED','INVALIDATED','CANCELLED')),
  history text[] not null default '{DRAFT}',
  review jsonb,
  reason text,
  activated timestamptz,
  entered timestamptz,
  entry numeric,
  quantity numeric,
  finished timestamptz,
  exit_price numeric,
  net numeric,
  primary key(id,version)
);
create unique index one_shadow on shadow_plans ((true))
  where state in ('DRAFT','REVIEW','APPROVED','ACTIVE','TRIGGERED');

--changeset trader:9 splitStatements:false
create function protect_shadow_version() returns trigger language plpgsql as $$
begin
  if (new.id,new.version,new.snapshot,new.generation,new.plan)
       is distinct from (old.id,old.version,old.snapshot,old.generation,old.plan)
     or (new.review is distinct from old.review and
         (old.state <> 'REVIEW' or old.review is not null or new.state not in ('APPROVED','REJECTED')))
     or (new.state in ('APPROVED','ACTIVE','TRIGGERED','EXECUTED')
         and (new.review->>'verdict') is distinct from 'APPROVE')
     or not (case old.state
       when 'DRAFT' then new.state in ('REVIEW','REJECTED','INVALIDATED')
       when 'REVIEW' then new.state in ('APPROVED','REJECTED','INVALIDATED')
       when 'APPROVED' then new.state in ('ACTIVE','INVALIDATED','REJECTED')
       when 'ACTIVE' then new.state in ('TRIGGERED','CANCELLED','EXPIRED','INVALIDATED')
       when 'TRIGGERED' then new.state in ('EXECUTED','EXPIRED','INVALIDATED')
       else false end)
  then raise exception 'Immutable shadow version or illegal transition';
  end if;
  return new;
end $$;
create trigger shadow_version_guard before update on shadow_plans
for each row execute function protect_shadow_version();

--changeset trader:10
alter table orders add column short_leg boolean not null default false,
  add column position_plan uuid, add column realized numeric, add column exit_reason text;
alter table orders alter column action set expression as
  (case when short_leg then case side when 'SELL' then 'OPEN_SHORT' else 'CLOSE' end
        when side='BUY' then 'OPEN_LONG' when side='SELL' then 'CLOSE' end);
create unique index plan_once on orders(plan_id) where plan_id is not null;
create unique index close_once on orders(position_plan) where action='CLOSE' and position_plan is not null;
create table sber_history (
  frame text not null, start_at timestamptz not null, candle jsonb not null,
  primary key(frame,start_at)
);
create table agent_daily (
  day date not null, role text not null, trust text not null, count bigint not null,
  primary key(day,role,trust)
);
alter table agent_memory add column plan_snapshot uuid;
create index agent_expiry on agent_memory(expires);

--changeset trader:11
alter table settings add column multi_paper boolean not null default false;
alter table agent_memory add column dataset text references research_datasets;
alter table agent_experiments add column step int check(step between 1 and 4);
create unique index experiment_step on agent_experiments(snapshot,step);

--changeset trader:12
alter table decisions add column accounted_at timestamptz;
create index decision_accounting on decisions ((coalesce(accounted_at,at_time)));

--changeset trader:13
alter table orders add column submitted_generation bigint;

--changeset trader:14
create table ai_limits (
  budget text primary key check (budget in ('TOTAL','TRADING','RESEARCH','LITE','ULTRA','MAX','PRO')),
  tokens bigint not null check (tokens >= 0)
);
alter table settings
  add column algo_enabled boolean not null default true,
  add column shadow_enabled boolean not null default true,
  add column halted boolean not null default false,
  add column editing_budget text,
  add column proposed_tokens bigint check (proposed_tokens >= 0),
  add column confirmation bigint;

--changeset trader:15
create table model_failures (
  decision_id bigint primary key,
  snapshot uuid,
  model text not null,
  role text,
  error_code text not null,
  response_excerpt text,
  created_at timestamptz not null default clock_timestamp()
);

--changeset trader:16
alter table orders add column experience_snapshot uuid, add column experience_started timestamptz;

--changeset trader:17
-- Two workers reading the same summary must not publish competing successors.
create unique index experience_revision on agent_memory (((result->>'revision')::bigint))
  where role='RESEARCHER' and prompt_version=4 and trust='INTERPRETATION';
