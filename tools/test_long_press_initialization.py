# Python · test_long_press_initialization.py · unittest / Python 3 · 构造期初始化静态护栏
import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
HOOK = ROOT / 'core/src/main/java/io/github/fplus/core/hook/HLongPressLayout.kt'


class LongPressInitializationTests(unittest.TestCase):
    """源码护栏，不代替 Android 构造与手机长按验收。"""

    def test_listener_initialization_is_not_in_parent_constructor_callback(self):
        source = HOOK.read_text(encoding='utf-8')
        # HookEntity 的构造器动态调用 onInit，BaseHook.handler 此时仍为 null。
        self.assertIsNone(re.search(r'override\s+fun\s+onInit\s*\(', source))

    def test_instance_initializer_follows_listener_state_fields(self):
        source = HOOK.read_text(encoding='utf-8')
        initializer = re.search(r'^    init\s*\{', source, re.MULTILINE)
        self.assertIsNotNone(initializer)
        for declaration in ('private val states =', 'private val hookedListenerClasses =',
                            'private val runtimeProbedViewClasses ='):
            with self.subTest(declaration=declaration):
                self.assertLess(source.index(declaration), initializer.start())
        self.assertIn('hookLongPressListenerClass(it, "dexkit")', source[initializer.start():])


if __name__ == '__main__':
    unittest.main()
