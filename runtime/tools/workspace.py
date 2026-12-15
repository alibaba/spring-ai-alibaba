"""Generate workspace manifests from the dependency graph."""
import json
import os
from pathlib import Path
modules = {
  "protocol": ("protocol", {}),
  "storage": ("storage", {"pg":"^8.16.0","aws4fetch":"^1.0.20"}),
  "core": ("core", ["protocol","storage"]),
  "mcp": ("sdk/mcp-ts", ["protocol"]),
  "connectors": ("connectors", ["protocol","core","mcp"]),
  "server": ("server", ["protocol","core","storage","connectors"]),
  "runtime-sdk": ("sdk/typescript", ["protocol"]),
  "adapter-sdk": ("sdk/adapter-ts", ["protocol","runtime-sdk"]),
  "hands-sdk": ("sdk/hands-ts", ["protocol","runtime-sdk"]),
  "ts-worker": ("workers/typescript", ["adapter-sdk","protocol","runtime-sdk"]),
  "hands": ("workers/hands", ["hands-sdk","protocol","runtime-sdk","mcp"]),
  "cli": ("clients/cli", ["runtime-sdk","protocol"]),
  "acp": ("clients/acp", ["runtime-sdk","protocol"]),
  "harness-tools": ("adapters/harness-tools", ["runtime-sdk","protocol"]),
}
def write(path,data):
    path.write_text(json.dumps(data,indent=2)+'\n')
projects=[]
for name,(folder,deps) in modules.items():
    path=Path(folder)
    path.joinpath('src').mkdir(exist_ok=True,parents=True)
    refs=[] if isinstance(deps,dict) else [{"path":os.path.relpath(modules[d][0],folder)} for d in deps]
    package={"name":"@saa/"+name,"version":"0.1.0","type":"module","files":["dist","!dist/*.tsbuildinfo","!dist/*.map"],"exports":{".":{"types":"./dist/index.d.ts","default":"./dist/index.js"}},"dependencies":deps if isinstance(deps,dict) else {"@saa/"+d:"workspace:*" for d in deps}}
    if name=='core':package['dependencies']['ajv']='^8.20.0'
    if name in ('mcp','harness-tools'):package['dependencies']['@modelcontextprotocol/sdk']='^1.25.2'
    if name in ('cli','hands','acp','server','ts-worker'):
        package["bin"]={"saa-"+name:"dist/index.js"}
    if name in ('cli','acp'):
        package['name']='@saa/runtime-'+name
        package['bin']={('saa-runtime' if name=='cli' else 'saa-runtime-acp'):'dist/index.js'}
    if name=='harness-tools':
        package["bin"]={"saa-mcp":"dist/stdio.js"}
        package["exports"]["./pi"]={"types":"./dist/pi.d.ts","default":"./dist/pi.js"}
    write(path/'package.json',package)
    write(path/'tsconfig.json',{"extends":os.path.relpath("tsconfig.base.json",folder),"compilerOptions":{"outDir":"dist","rootDir":"src","tsBuildInfoFile":"dist/tsconfig.tsbuildinfo"},"include":["src/**/*.ts"],"references":refs})
    projects.append({"path":folder})
write(Path("tsconfig.json"),{"files":[],"references":projects})
