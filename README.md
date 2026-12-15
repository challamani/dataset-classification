# Dataset Classification
The `dataset-classification` service generates a Dynamic dataset classification tree based on the dataset metadata.

## Running and scaling

Build and run with Java 21 and Maven:

```sh
mvn test
mvn spring-boot:run
```

Records are appended to immutable JSONL chunks under `dataset.storage-dir` (default
`./data`). Configure this directory on a persistent volume with sufficient disk space;
it must support atomic file moves. Uploads are published only after the whole request
succeeds. A classification reads a snapshot of the published chunks, so concurrent
uploads are visible on the next request. Dataset names may contain only ASCII letters,
digits, `_` and `-`. The JSON array endpoint streams records instead of buffering the
entire request. Single-record and array uploads append to existing data.

The classifier reads one record at a time and builds a case-insensitive grouping tree
in one pass. Heap usage depends on the number of distinct groups and the size of the
response, not just the input size; a high-cardinality tree can still be large. There is
no fixed heap guarantee for arbitrary workbooks or group cardinality. Use disk quotas,
request limits, and access controls appropriate for the deployment. The service does
not currently provide dataset deletion, distributed processing, or downloadable
per-group CSV files; `fileName` is a suggested name only.
Ordered maps provide exact group lookup without retaining records or building per-record
bitmaps. Bloom filters would not replace exact matching, and Spark or Flink would add
deployment and data-transfer overhead for this single-node workload.

### Classification algorithm

This is a **single-pass hierarchical aggregation**, not a trained machine-learning
classifier. For each streamed record, it evaluates the configured decisions in order
at each level, then looks up or creates a child group and increments its count.
Children are held in case-insensitive `TreeMap`s (balanced search trees), so each
lookup costs O(log B) comparisons for B children; decisions cost up to O(D) per
level. For N records and L levels, aggregation is approximately O(N × L × (D + log B)),
excluding string comparison and parsing costs. Tree and response memory grow with
the number and size of distinct group paths, not just the input record count.

### Pull request checks

GitHub Actions runs `mvn verify` on pull requests and pushes to `master` with Java 21.
The build includes HTTP and integration tests plus the opt-in two-million-record
regression with a 512 MiB test JVM heap; test reports are retained as an artifact.
To run the same checks locally:

```sh
mvn -DlargeDatasetTest=true -DargLine=-Xmx512m verify
```

Local measurements with Java 21, a 128 MiB maximum heap, and 2 CPUs:

- A generated 47.3 MiB XLSX with two million rows across two worksheets, two million
  distinct shared-string IDs, and 100 leaf groups uploaded in 15.11 seconds and
  classified in 1.92 seconds. The JVM's peak resident memory was about 225 MiB;
  the persisted dataset occupied 182 MiB.
- A generated JSON array with two million rows and 100,000 leaf groups uploaded in
  4.19 seconds and classified in 2.60 seconds. Peak JVM resident memory was about
  244 MiB, and the response was 23 MiB.

All group counts were verified. These single-run results are not general throughput or
memory guarantees; hardware, record width, cardinality, concurrent requests, workbook
layout, and disk speed all matter. The opt-in regression test generates and checks two
million records with 100,000 leaf groups, requiring temporary disk space:

```sh
mvn -DlargeDatasetTest=true -Dtest=LargeDatasetTest -DargLine=-Xmx128m test
```

### Upload an Excel workbook

```sh
curl -F file=@employees.xlsx http://localhost:8080/api/dataset/employee/xlsx
```

Excel supports at most 1,048,576 rows per worksheet, including the header. To import
two million records from one workbook, split them across worksheets and opt in to
reading all of them:

```sh
curl -F file=@employees.xlsx 'http://localhost:8080/api/dataset/employee/xlsx?allSheets=true'
```

By default, only the first worksheet is read. With `allSheets=true`, all sheets,
including hidden sheets, must be worksheets with identical headers in the same order;
the entire upload is discarded if any sheet fails. Alternatively, upload multiple
workbooks to the same dataset: each successful upload appends records.

Each worksheet's first row supplies unique, nonempty column names matching the
metadata. Subsequent nonempty rows are appended as flat records. The importer streams
XLSX XML and keeps the shared-string index on temporary disk with a bounded in-memory
cache; it uses
disk space for the uploaded workbook, shared strings, and the staged dataset. Only
`.xlsx` files are supported, not `.xls`, encrypted files, or external worksheets.
Cells are imported as text using their stored values, not Excel's display formatting:
enter identifiers with leading zeroes as text; dates formatted as numeric Excel serials
remain serial numbers. Formula cells require a cached value saved by Excel; formulas
are not evaluated. Error cells, duplicate or blank headers, and malformed workbooks
fail the upload. The default multipart upload limit is 1 GB and can be changed with
Spring's `spring.servlet.multipart.max-file-size` and `max-request-size` properties.
Individual XML entries are limited to 2 GiB and cell text to 1,000,000 characters.

Classification decisions are evaluated in metadata order, with the first matching
decision used at each level. The configured order price ranges intentionally leave
gaps (including 10000); unmatched records are counted at their matched ancestors and
reported in the server log. Missing or non-scalar classification attributes fail the
request. Node names encode `%` as `%25`, `.` as `%2E`, and an empty segment as `%00`
to keep paths unambiguous; labels retain the original value.

## Table of Contents

- [About Dataset Metadata](#dataset-metadata)
- [Classification Options](#classification-options)
- [Usage](#usage)
  - [Create dataset records](#datasetentity)
  - [Generate classification tree](#generate-classification-tree)
  - [Render classification tree view](#classification-tree-view)
- [Org-Chart View](#googles-org-chart-integration)

### Dataset Metadata
The dataset metadata is a json input to dataset-classification service, it describes about the node/attribute types (root, parent, split, and data) of a dataset, each associated with specific positions within the classification options list, based on the hierarchical position aggregation (records grouping) will get applied.

Example metadata with a two-classification option for employee dataset.
```json
{
  "name": "employee",
  "classificationNodes": [
    {
      "name": "superDepartment",
      "type": "parent",
      "dataType": "string",
      "decisions": [{"type": "STRING_EQ", "value": null,"nodeLabel": null}]
    },
    {
      "name": "department",
      "type": "parent",
      "dataType": "string",
      "decisions": [{"type": "STRING_EQ","value": null,"nodeLabel": null}]
    },
    {
      "name": "project",
      "type": "parent",
      "dataType": "string",
      "decisions": [{"type": "STRING_EQ","value": null,"nodeLabel": null}]
    },
    {
      "name": "team",
      "type": "parent",
      "dataType": "string",
      "decisions": [{"type": "STRING_EQ","value": null,"nodeLabel": null}]
    },
    {
      "name": "skill",
      "type": "data",
      "dataType": "string",
      "decisions": [{"type": "STRING_EQ","value": null,"nodeLabel": null}]
    }
  ],
  "classificationOptions": [
    {
      "name": "superDepartment.department.project.team",
      "nodeLevels": [
        {"name": "superDepartment","executionId": 0},
        {"name": "department","executionId": 1},
        {"name": "project","executionId": 2},
        {"name": "team","executionId": 3}
      ]
    },
    {
      "name": "superDepartment.department.skill",
      "nodeLevels": [
        {"name": "superDepartment","executionId": 0},
        {"name": "department","executionId": 1},
        {"name": "skill","executionId": 2}
      ]
    }
  ]
}
```

### Classification Options

The classification option is a mandatory input to perform the multi-grouping on the given dataset. Subsequently,the classification tree is constructed in alignment with this input

Note: 
1. We can generate multiple classification options for a dataset by considering the cardinality of its attributes and the interrelationships between them.
2. The current classification-tree project supports "atomic attribute" values, representing flat dataset records. However, it lacks support for datasets containing complex attribute values, such as object types
3. In the future, the `dataset-classification` service will extend support to dataset attributes characterized by `high cardinality`, `primitive` list types, and `comma-separated` values. This expansion necessitates the creation of `logical reference nodes` to ensure efficient classification.   

### Usage

#### Dataset/Entity
The project classifies flat dataset attributes. Records are stored on disk and parsed one at a time during classification.

An example rest-api call to store dataset records for `employee dataset classification`
```curl
#http://localhost:8080/api/dataset/{datasetName}/records
curl --location 'http://localhost:8080/api/dataset/employee/records' \
--header 'Content-Type: application/json' \
--data '[
        {
            "superDepartment": "Finance",
            "department": "Accounting",
            "project": "ReportingSystem",
            "team": "Accounting",
            "skill": "Analyst",
            "experience": 2,
            "name":"bob"
        },
        {
            "superDepartment": "SuperSpecial2024",
            "department": "GenAI",
            "project": "NoCodeProj",
            "team": "GenAIDevTeam",
            "skill": "Python",
            "experience": 4,
            "name":"bob"
        }
    ]'
```
#### Generate Classification Tree

An example request to create a classification tree on an employee dataset
##### Request
```curl
### http://localhost:8080/api/classificationTree/{datasetName}/{classificationOption}
curl --location 'http://localhost:8080/api/classificationTree/employee/superDepartment.department.skill' 
```

##### Response
```json
{
    "responseCode": "0",
    "responseDescription": "Success",
    "decisionTree": {
        "level": 0,
        "name": "ROOT",
        "label": "ROOT",
        "children": [
            {
                "level": 1,
                "name": "Engineering",
                "label": "Engineering (3)",
                "parent": "ROOT",
                "children": [
                    {
                        "level": 2,
                        "name": "Engineering.Ecom",
                        "label": "Ecom (3)",
                        "parent": "Engineering",
                        "children": [
                            {
                                "level": 3,
                                "name": "Engineering.Ecom.BackendDev",
                                "label": "BackendDev (1)",
                                "parent": "Engineering.Ecom",
                                "recordsCount": 1,
                                "fileName": "Engineering_Ecom_BackendDev.csv"
                            },
                            {
                                "level": 3,
                                "name": "Engineering.Ecom.WebDev",
                                "label": "WebDev (2)",
                                "parent": "Engineering.Ecom",
                                "recordsCount": 2,
                                "fileName": "Engineering_Ecom_WebDev.csv"
                            }
                        ],
                        "recordsCount": 3
                    }
                ],
                "recordsCount": 3
            },
            {
                "level": 1,
                "name": "superSpecial",
                "label": "superSpecial (7)",
                "parent": "ROOT",
                "children": [
                    {
                        "level": 2,
                        "name": "superSpecial.GenAI",
                        "label": "GenAI (3)",
                        "parent": "superSpecial",
                        "children": [
                            {
                                "level": 3,
                                "name": "superSpecial.GenAI.PythonDev",
                                "label": "PythonDev (3)",
                                "parent": "superSpecial.GenAI",
                                "recordsCount": 3,
                                "fileName": "superSpecial_GenAI_PythonDev.csv"
                            }
                        ],
                        "recordsCount": 3
                    },
                    {
                        "level": 2,
                        "name": "superSpecial.ML",
                        "label": "ML (4)",
                        "parent": "superSpecial",
                        "children": [
                            {
                                "level": 3,
                                "name": "superSpecial.ML.WebDev",
                                "label": "WebDev (2)",
                                "parent": "superSpecial.ML",
                                "recordsCount": 2,
                                "fileName": "superSpecial_ML_WebDev.csv"
                            },
                            {
                                "level": 3,
                                "name": "superSpecial.ML.Backend",
                                "label": "Backend (2)",
                                "parent": "superSpecial.ML",
                                "recordsCount": 2,
                                "fileName": "superSpecial_ML_Backend.csv"
                            }
                        ],
                        "recordsCount": 4
                    }
                ],
                "recordsCount": 7
            }
        ]
    }
}
```

#### Classification-tree view
```curl
#### To render the classification-tree view, we can invoke the GET endpoint on the browser.
### http://localhost:8080/api/classificationTree/{datasetName}/{classificationOption}/tree-view

http://localhost:8080/api/classificationTree/employee/superDepartment.department.skill/tree-view
```

### Google's Org Chart integration

#### Example
```javascript
google.charts.load('current', {packages:["orgchart"]});
google.charts.setOnLoadCallback(drawChart);

function drawChart(){
    var data = new google.visualization.DataTable();
    data.addColumn('string', 'Name');
    data.addColumn('string', 'Parent');
    data.addColumn('string', 'ToolTip');

    fetch("http://localhost:8080/api/classificationNodeRelation/order/state.category.zipCode")
    .then(response => response.json())
    .then(apiData => {
    
        apiData.forEach(item => {
            data.addRow([{'v':item.name, 'f':item.name+'<div style="color:red; font-style:italic">'+item.label+'</div>'},item.parentNode, '']);
        });
        
         // chart options
         var options = {
            size: 'medium', 
            allowCollapse: true,
            allowHtml: true
         };

         var chart = new google.visualization.OrgChart(document.getElementById('order_chart_div'));
         chart.draw(data, options);
      });
}
```

![Classification Chart View](https://github.com/challamani/dataset-classification/blob/master/src/main/resources/images/googles_org_chart_screenshot.png)

