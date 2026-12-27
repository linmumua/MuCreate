import zipfile
from pathlib import Path

p = Path("E:/我的世界插件/folia测试端/plugins/CraftEngine/generated/resource_pack.zip")
print("exists:", p.is_file())
z = zipfile.ZipFile(p)
names = [n for n in z.namelist() if "create/items/" in n]
print("create items 条目:", names)
for n in names[:3]:
    print(n, "->", z.read(n).decode("utf-8"))
