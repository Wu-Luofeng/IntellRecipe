import re
from pathlib import Path

base = Path(r"E:\study\javaCode\springboot\IntellRecipe")
modules = ["user-service", "item-service", "voucher-service",
           "diet-service", "recipe-service", "intellrecipe-gateway"]

pattern_block = (
    '  pattern:\n'
    '    console: "%d{yyyy-MM-dd HH:mm:ss.SSS} %5p [%X{traceId:-}] [%15.15t] %-40.40logger{39} : %m%n"\n'
    '    file: "%d{yyyy-MM-dd HH:mm:ss.SSS} %5p [%X{traceId:-}] [%15.15t] %-40.40logger{39} : %m%n"\n'
)

for m in modules:
    for name in ("application.yml", "application.example.yml"):
        f = base / m / "src" / "main" / "resources" / name
        if not f.exists():
            print(f"SKIP(missing) {f}")
            continue
        text = f.read_text(encoding="utf-8")
        if "X{traceId" in text:
            print(f"SKIP(already) {m}/{name}")
            continue
        lines = text.splitlines(keepends=True)
        out = []
        inserted = False
        for i, line in enumerate(lines):
            out.append(line)
            if not inserted and re.match(r"^logging:\s*$", line):
                # 在 logging: 后立即插入 pattern 块（保持 2 空格缩进）
                out.append(pattern_block)
                inserted = True
        if not inserted:
            print(f"NO logging: block in {m}/{name}")
            continue
        f.write_text("".join(out), encoding="utf-8")
        print(f"PATCHED {m}/{name}")
