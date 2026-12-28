/*
 * Trusted build entry. Do not replace with src/index.tsx in lynx.config.ts:
 * this wrapper keeps the shared base stylesheet in every project, including
 * projects created before the stylesheet existed and whose src/index.tsx is
 * editable. The stylesheet is evaluated before the app module.
 */
import './workbench-base.css';
import './src/index';
