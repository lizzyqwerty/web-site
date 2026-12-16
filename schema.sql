CREATE TABLE IF NOT EXISTS accounts(
 id serial PRIMARY KEY, login varchar(32) UNIQUE NOT NULL,
 secret text NOT NULL, role text NOT NULL DEFAULT 'Читатель'
 CHECK(role IN ('Читатель','Бухгалтер','Администратор')));
CREATE TABLE IF NOT EXISTS firms(
 id serial PRIMARY KEY, name varchar(90) NOT NULL UNIQUE,
 code varchar(12) UNIQUE NOT NULL CHECK(code ~ '^ORG-[0-9]{4}$'));
CREATE TABLE IF NOT EXISTS charges(
 id serial PRIMARY KEY, firm int NOT NULL REFERENCES firms,
 tax varchar(60) NOT NULL, period varchar(7) NOT NULL CHECK(period ~ '^[0-9]{4}-Q[1-4]$'),
 due date NOT NULL, amount numeric(14,2) NOT NULL CHECK(amount>0),
 UNIQUE(firm,tax,period));
CREATE TABLE IF NOT EXISTS payments(
 id serial PRIMARY KEY, charge int NOT NULL REFERENCES charges,
 paid_on date NOT NULL, amount numeric(14,2) NOT NULL CHECK(amount>0),
 receipt varchar(40) UNIQUE NOT NULL);
CREATE OR REPLACE VIEW ledger AS
 SELECT c.*, f.name, f.code, coalesce(sum(p.amount),0) paid,
 c.amount-coalesce(sum(p.amount),0) balance
 FROM charges c JOIN firms f ON f.id=c.firm
 LEFT JOIN payments p ON p.charge=c.id GROUP BY c.id,f.id;
