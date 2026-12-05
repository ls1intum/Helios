# Diagrams

UML diagrams for the Requirements and System Design. The `.puml` files are the source; the `.svg` files are generated from them so the documents render without tooling.

| File | UML diagram type | Used in |
|---|---|---|
| `01-use-cases` | Use case | Requirements §2.2 |
| `02-components` | Component | Requirements §2.1, System Design §2.1 |
| `03-deployment` | Deployment | System Design §2.2 |
| `04-domain-model` | Class | System Design §3 |
| `05-deployment-states` | State machine | System Design §4.1 |
| `06-seq-deploy` | Sequence | System Design §4.2 |

`style.iuml` holds the shared look. Two further diagrams (enrollment sequence, agent activity) were dropped as redundant with the text; their sources are in `../archive/diagrams/`.

## Re-rendering

Requires [PlantUML](https://plantuml.com) (Java) and Graphviz (`dot`):

```bash
cd diagrams
java -Djava.awt.headless=true -jar plantuml.jar -tsvg -charset UTF-8 0*.puml
```
