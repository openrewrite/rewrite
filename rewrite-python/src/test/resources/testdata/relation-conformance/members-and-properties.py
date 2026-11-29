# cells: How a member finds its owner
# cells: Where a declaration's type lives
# cells: Properties, indexers, events
# cells: Receiver kinds
# cells: Visibility
class Holder:
    field: int = 1
    _private: int = 1

    @property
    def prop(self) -> str: return ""

    def method(self) -> int: return 1

    @classmethod
    def on_class(cls) -> int: return 1

    @staticmethod
    def on_nothing() -> int: return 1

holder: Holder = Holder()
through_field: int = Holder().field
through_property: str = Holder().prop
an_int: int = 1
