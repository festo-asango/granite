-- A small online shop. Run with:  java -cp out granite.Main examples/shop.sql

CREATE TABLE customers (id INT PRIMARY KEY, name TEXT NOT NULL, city TEXT);
CREATE TABLE products  (id INT PRIMARY KEY, name TEXT NOT NULL, category TEXT, price REAL);
CREATE TABLE orders    (id INT PRIMARY KEY, customer_id INT, product_id INT, qty INT);
CREATE INDEX orders_customer ON orders(customer_id);

INSERT INTO customers VALUES
  (1, 'Amani', 'Nairobi'), (2, 'Brian', 'Mombasa'), (3, 'Wanjiru', 'Nairobi'),
  (4, 'Otieno', 'Kisumu'), (5, 'Zawadi', NULL);

INSERT INTO products VALUES
  (10, 'Laptop', 'electronics', 899.0), (11, 'Headphones', 'electronics', 59.5),
  (12, 'Desk', 'furniture', 240.0), (13, 'Chair', 'furniture', 120.0), (14, 'Coffee', 'grocery', 8.25);

INSERT INTO orders VALUES
  (100, 1, 10, 1), (101, 1, 11, 2), (102, 2, 14, 10), (103, 3, 12, 1),
  (104, 3, 13, 2), (105, 3, 11, 1), (106, 4, 14, 3);

-- revenue per customer, best first (JOIN + GROUP BY + aggregate + ORDER BY)
SELECT c.name, COUNT(*) AS orders, SUM(o.qty * p.price) AS revenue
FROM orders o
JOIN customers c ON c.id = o.customer_id
JOIN products p ON p.id = o.product_id
GROUP BY c.name
ORDER BY revenue DESC;

-- customers with no orders (LEFT JOIN + IS NULL)
SELECT c.name, COALESCE(c.city, '(unknown)') AS city
FROM customers c LEFT JOIN orders o ON o.customer_id = c.id
WHERE o.id IS NULL;

-- category summary with HAVING
SELECT category, COUNT(*) AS products, ROUND(AVG(price), 2) AS avg_price, MAX(price) AS top
FROM products GROUP BY category HAVING COUNT(*) > 1 ORDER BY avg_price DESC;

-- the planner uses the primary-key index here...
EXPLAIN SELECT * FROM products WHERE id = 12;

-- ...and the secondary index plus primary-key lookups for the joins here
EXPLAIN SELECT p.name FROM orders o JOIN products p ON p.id = o.product_id WHERE o.customer_id = 3;

UPDATE products SET price = price * 0.9 WHERE category = 'furniture';
SELECT name, price FROM products WHERE price BETWEEN 100 AND 300 ORDER BY price;

-- constraints are enforced, and a failing statement changes nothing
INSERT INTO customers VALUES (6, 'Neema', 'Nakuru'), (1, 'Duplicate', 'Nowhere');
SELECT COUNT(*) AS customers FROM customers;
