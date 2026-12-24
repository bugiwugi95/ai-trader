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
