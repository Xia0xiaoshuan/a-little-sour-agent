import importlib

for name in ["tensorflow", "keras", "numpy", "pandas", "sklearn", "jieba", "matplotlib", "docx"]:
    try:
        module = importlib.import_module(name)
        print(name + ": " + str(getattr(module, "__version__", "ok")))
    except Exception:
        print(name + ": MISSING")
