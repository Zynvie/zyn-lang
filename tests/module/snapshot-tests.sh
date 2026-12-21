# assertSnapshot writes the snapshot the first time, compares after that, and zyn test --update writes it anew
cat > shop.zyn <<'EOF'
data Item(name: String, price: Int)

var currency = "EUR"

fn receipt(items: List<Item>): String = items.map({ i -> "{i.name}: {i.price} {currency}" }).joinToString("\n")

test "a receipt" {
    assertSnapshot(receipt([Item("tea", 3), Item("cake", 4)]))
    assertSnapshot(Item("jam", 5))
}

test "one item of {n}" for n in [1, 2] {
    assertSnapshot(receipt([Item("tea", n)]))
}
EOF
$ZYN test shop.zyn
echo "exit: $?"
cat __snapshots__/shop.zyn.snap
$ZYN test shop.zyn
echo "exit: $?"
sed 's/var currency = "EUR"/var currency = "USD"/' shop.zyn > changed.zyn && mv changed.zyn shop.zyn
$ZYN test shop.zyn
echo "exit: $?"
$ZYN test --update shop.zyn
echo "exit: $?"
$ZYN test shop.zyn
echo "exit: $?"
cat __snapshots__/shop.zyn.snap
cat > outside.zyn <<'EOF'
fn main() {
    assertSnapshot(1)
}
EOF
$ZYN run outside.zyn
echo "exit: $?"
