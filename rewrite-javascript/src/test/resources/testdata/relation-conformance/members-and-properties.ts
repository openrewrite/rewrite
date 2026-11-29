// cells: How a member finds its owner
// cells: Where a declaration's type lives
// cells: Properties, indexers, events
// cells: Visibility
class Holder {
    field: number = 1;
    get property(): string { return "" }
    private hidden: boolean = true;
    [key: string]: unknown;
    method(): number { return 1 }
}

let holder: Holder = new Holder();
let throughField: number = new Holder().field;
let throughProperty: string = new Holder().property;
let throughIndexer: unknown = new Holder()["anything"];
