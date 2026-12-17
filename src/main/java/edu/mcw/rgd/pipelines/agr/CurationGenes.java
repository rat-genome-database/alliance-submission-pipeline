package edu.mcw.rgd.pipelines.agr;

import edu.mcw.rgd.datamodel.*;
import edu.mcw.rgd.process.Utils;

import java.io.BufferedReader;
import java.util.*;
import java.util.Map;

public class CurationGenes extends CurationObject {

    public List<GeneModel> gene_ingest_set = new ArrayList<>();

    /** HGNC ids of genes that have phenotype data; populated from the AGR phenotype JSON */
    private Set<String> phenotypeHgncIds = Collections.emptySet();

    public void setPhenotypeHgncIds(Set<String> phenotypeHgncIds) {
        this.phenotypeHgncIds = phenotypeHgncIds;
    }

    /**
     * Load HGNC ids from an AGR phenotype JSON file, plain or gzipped (by .gz extension).
     * <p>
     * Assumes each occurrence of the {@code "objectId"} field with an {@code HGNC:xxx}
     * value sits on its own line, so we can scan line-by-line and pull the value out
     * with a simple substring instead of streaming the JSON parser through a 277 MB file.
     */
    public static Set<String> loadPhenotypeHgncIds(String filename) throws Exception {
        Set<String> hgncIds = new HashSet<>();
        final String marker = "\"objectId\"";
        try( BufferedReader br = Utils.openReaderUtf8(filename) ) {
            String line;
            while( (line = br.readLine()) != null ) {
                int idx = line.indexOf(marker);
                if( idx < 0 ) {
                    continue;
                }
                int hgncStart = line.indexOf("\"HGNC:", idx);
                if( hgncStart < 0 ) {
                    continue;
                }
                hgncStart++; // skip the opening quote
                int hgncEnd = line.indexOf('"', hgncStart);
                if( hgncEnd < 0 ) {
                    continue;
                }
                hgncIds.add(line.substring(hgncStart, hgncEnd));
            }
        }
        return hgncIds;
    }

    public GeneModel add(Gene g, Dao dao, String curie, Set<String> canonicalProteins) throws Exception {

        GeneModel m = new GeneModel();
        m.primary_external_id = curie;

        m.taxon_curie = "NCBITaxon:" + SpeciesType.getTaxonomicId(g.getSpeciesTypeKey());
        m.gene_type_curie = Utils.NVL(g.getSoAccId(), "SO:0000704");  // if SO acc id not provided, use 'gene' SO:0000704
        m.data_provider_dto.setCrossReferenceDTO("RGD:"+g.getRgdId(), "gene", "RGD");

        if( g.getSymbol().contains("<") || g.getSymbol().contains("'") || g.getSymbol().contains("\"")) {
            System.out.println(" ### punctuation RGD:"+g.getRgdId()+" ["+g.getSymbol()+"]");
        }
        Map symbolDTO = new HashMap<>();
        symbolDTO.put("display_text", g.getSymbol());
        symbolDTO.put("format_text", getHumanFriendlyName(g.getSymbol(), g.getRgdId())); // no html tags in format_text
        symbolDTO.put("internal", false);
        symbolDTO.put("name_type_name", "nomenclature_symbol");
        m.gene_symbol_dto = symbolDTO;

        if( !Utils.isStringEmpty( g.getName()) ) {
            Map nameDTO = new HashMap<>();
            nameDTO.put("display_text", g.getName());
            nameDTO.put("format_text", getHumanFriendlyName(g.getName(), g.getRgdId()));
            nameDTO.put("internal", false);
            nameDTO.put("name_type_name", "full_name");
            m.gene_full_name_dto = nameDTO;
        }

        RgdId id = dao.getRgdId(g.getRgdId());
        if( !id.getObjectStatus().equals("ACTIVE") ) {
            m.obsolete = true;
        }

        m.date_created = Utils2.formatDate(id.getCreatedDate());
        if( id.getLastModifiedDate()!=null ) {
            m.date_updated = Utils2.formatDate(id.getLastModifiedDate());
        }

        m.gene_secondary_id_dtos = getSecondaryIdentifiers(curie, g.getRgdId(), dao);
        m.gene_synonym_dtos = getSynonyms(g.getRgdId(), dao);

        Map gcrpXref = new HashMap();
        m.cross_reference_dtos = getCrossReferences(g, dao, canonicalProteins, gcrpXref);
        if( !gcrpXref.isEmpty() ) {
            m.gcrp_cross_reference_dto = gcrpXref;
        }

        m.note_dtos = getNotes_DTO(g);
        if( EMIT_GENE_CHANGE_EVENTS ) {
            m.gene_change_event_dtos = getChangeEvents(curie, g.getRgdId(), dao);
        }

        synchronized(gene_ingest_set) {
            gene_ingest_set.add(m);
        }

        return m;
    }


    /** submit gene change events (gene_change_event_dtos); off until the Alliance starts accepting them (Oct 2026) */
    static final boolean EMIT_GENE_CHANGE_EVENTS = false;

    /**
     * gene change events (LinkML v2.18.0+, GeneChangeEventSlotAnnotationDTO): renames from NOMEN_EVENTS
     */
    List getChangeEvents(String curie, int rgdId, Dao dao) throws Exception {

        List results = new ArrayList();
        for( NomenclatureEvent event: dao.getNomenEvents(rgdId) ) {
            Map ev = getRenameEvent(curie, event, dao);
            if( ev!=null ) {
                results.add(ev);
            }
        }
        return results.isEmpty() ? null : results;
    }

    /** 'rename' event when the symbol and/or name changed; null for status-only events and initial assignments */
    Map getRenameEvent(String curie, NomenclatureEvent event, Dao dao) throws Exception {

        boolean symbolChanged = event.getPreviousSymbol()!=null && !event.getPreviousSymbol().equals(event.getSymbol());
        boolean nameChanged = event.getPreviousName()!=null && !event.getPreviousName().equals(event.getName());
        if( !symbolChanged && !nameChanged ) {
            return null;
        }

        Map ev = new HashMap();
        ev.put("gene_identifier", curie);
        ev.put("event_type_name", "rename");
        ev.put("internal", false);
        ev.put("created_by_curie", "RGD");
        if( symbolChanged ) {
            ev.put("symbol_renamed_from", event.getPreviousSymbol());
            ev.put("symbol_renamed_to", event.getSymbol());
        }
        if( nameChanged ) {
            ev.put("full_name_renamed_from", event.getPreviousName());
            ev.put("full_name_renamed_to", event.getName());
        }

        String status = event.getNomenStatusType();
        if( "APPROVED".equals(status) || "PROVISIONAL".equals(status) ) {
            ev.put("event_status_name", status.toLowerCase());
        }
        if( event.getEventDate()!=null ) {
            ev.put("date_created", Utils2.formatDate(event.getEventDate()));
        }
        if( !Utils.isStringEmpty(event.getRefKey()) ) {
            int refRgdId = dao.getRefRgdId(Integer.parseInt(event.getRefKey()));
            if( refRgdId!=0 ) {
                List<String> refRgdIds = new ArrayList<>();
                refRgdIds.add("RGD:"+refRgdId);
                ev.put("evidence_curies", refRgdIds);
            }
        }
        return ev;
    }


    final String[] aliasTypes = {"old_gene_name","old_gene_symbol"};
    List getSynonyms(int rgdId, Dao dao) throws Exception {
        List<Alias> aliases = dao.getAliases(rgdId, aliasTypes);
        if( aliases.isEmpty() ) {
            return null;
        }
        List results = new ArrayList();
        for( Alias a: aliases ) {
            HashMap synonym = new HashMap();
            synonym.put("internal", false);
            synonym.put("display_text", a.getValue());
            synonym.put("format_text", a.getValue());
            synonym.put("name_type_name", a.getTypeName().equals("old_gene_symbol") ? "nomenclature_symbol" : "full_name");
            results.add(synonym);
        }
        return results;
    }


    List getCrossReferences(Gene g, Dao dao, Set<String> canonicalProteins, Map gcrpXref) throws Exception {

        // xrefs must be unique by RGDID|XDBKEY|ACC
        List<XdbId> ids = loadUniqueXdbIds(g.getRgdId(), dao);

        List results = new ArrayList();

        if( g.getSpeciesTypeKey()==SpeciesType.HUMAN ) {
            addGenePhenotypeXref(results, ids, g);
        }

        if( ids.isEmpty() ) {
            return null;
        }
        for( XdbId id: ids ) {

            String curie = null;
            String pageArea = null;
            String prefix = null;

            if( id.getXdbKey()==XdbId.XDB_KEY_UNIPROT ) {
                curie = "UniProtKB:" + id.getAccId();
                prefix = "UniProtKB";
                pageArea = "protein";
                if (canonicalProteins.contains(id.getAccId())) {
                    //pageArea = "canonical_protein";
                    pageArea = "default";

                    gcrpXref.put("internal", false);
                    gcrpXref.put("referenced_curie", curie);
                    gcrpXref.put("display_name", curie);
                    gcrpXref.put("prefix", prefix);
                    gcrpXref.put("page_area", pageArea);
                    continue;
                }
            }
            else if( id.getXdbKey()==XdbId.XDB_KEY_OMIM ) {
                curie = "OMIM:" + id.getAccId();
                prefix = "OMIM";
                pageArea = "gene";
            }
            else if( id.getXdbKey()==XdbId.XDB_KEY_ENSEMBL_GENES ) {
                curie = "ENSEMBL:" + id.getAccId();
                prefix = "ENSEMBL";
                pageArea = "gene";
            }
            else if( id.getXdbKey()==XdbId.XDB_KEY_NCBI_GENE ) {
                curie = "NCBI_Gene:" + id.getAccId();
                prefix = "NCBI_Gene";
                pageArea = "gene";
            }
            else if( id.getXdbKey()==XdbId.XDB_KEY_HGNC ) {
                if( id.getAccId().startsWith("HGNC:") ) {
                    curie = id.getAccId();
                    prefix = "HGNC";
                    pageArea = "gene";
                } else {
                    curie = "HGNC:" + id.getAccId();
                    prefix = "HGNC";
                    pageArea = "gene";
                }
            }
            else if( id.getXdbKey()==68 ) {
                curie = "RNAcentral:" + id.getAccId();
                prefix = "RNAcentral";
                pageArea = "gene";
            }
            else if( id.getXdbKey()==XdbId.XDB_KEY_PANTHER ) {
                curie = "PANTHER:" + id.getAccId();
                prefix = "PANTHER";
                pageArea = "protein";
            }

            // not sure why other values did not work
            pageArea = "default";

            if( curie!=null ) {
                HashMap xref = new HashMap();
                xref.put("internal", false);
                xref.put("referenced_curie", curie);
                xref.put("display_name", curie);
                xref.put("prefix", prefix);
                xref.put("page_area", pageArea);
                results.add(xref);
            }
        }
        return results;
    }

    void addGenePhenotypeXref( List results, List<XdbId> ids, Gene g ) {

        if( phenotypeHgncIds.isEmpty() ) {
            return;
        }

        // gate on whether the gene has phenotype data: look up its HGNC accession in the set
        String hgncCurie = null;
        for( XdbId id: ids ) {
            if( id.getXdbKey() == XdbId.XDB_KEY_HGNC ) {
                hgncCurie = id.getAccId().startsWith("HGNC:") ? id.getAccId() : "HGNC:" + id.getAccId();
                break;
            }
        }
        if( hgncCurie == null || !phenotypeHgncIds.contains(hgncCurie) ) {
            return;
        }

        // emit the xref using the gene's RGD identifier rather than its HGNC id
        String rgdCurie = "RGD:" + g.getRgdId();
        HashMap xref = new HashMap();
        xref.put("internal", false);
        xref.put("referenced_curie", rgdCurie);
        xref.put("display_name", "RGD");
        xref.put("prefix", "RGD");
        xref.put("page_area", "gene/phenotypes");
        results.add(xref);
    }

    static List<Integer> ALLOWED_XREF_XDB_KEYS = new ArrayList<>( Arrays.stream(new int[]{
        XdbId.XDB_KEY_UNIPROT,
        XdbId.XDB_KEY_OMIM,
        XdbId.XDB_KEY_ENSEMBL_GENES,
        XdbId.XDB_KEY_NCBI_GENE,
        XdbId.XDB_KEY_HGNC,
        68, // RNACentral
        XdbId.XDB_KEY_PANTHER,
    }).boxed().toList());

    List<XdbId> loadUniqueXdbIds( int rgdId, Dao dao ) throws Exception {

        List<XdbId> ids = dao.getXdbIds(ALLOWED_XREF_XDB_KEYS, rgdId);

        Set<String> xrefIds = new HashSet<>();

        // xrefs must be unique by RGDID|XDBKEY|ACC
        List<XdbId> uniqueIds = new ArrayList<>();
        for( XdbId xdbId: ids ) {

            // for PANTHER, accessions are like PTHR24061 or PTHR24061:SF411
            // remove the part after ':'
            if( xdbId.getXdbKey()==XdbId.XDB_KEY_PANTHER ) {
                int colonPos = xdbId.getAccId().indexOf(':');
                if( colonPos>0 ) {
                    xdbId.setAccId( xdbId.getAccId().substring(0, colonPos) );
                }
            }

            String xrefId = xdbId.getRgdId()+"|"+xdbId.getXdbKey()+"|"+xdbId.getAccId();
            if( xrefIds.add( xrefId ) ) {
                uniqueIds.add(xdbId);
            }
        }
        return uniqueIds;
    }

    List getNotes_DTO(Gene g) throws Exception {

        String geneSynopsis;
        // emit merged-descriptions (AGR automated desc merged with RGD automated desc) for rat genes
        if( g.getSpeciesTypeKey()==SpeciesType.RAT ) {
            geneSynopsis = g.getMergedDescription();
        } else { // and RGD automated desc for human genes
            geneSynopsis = Utils.getGeneDescription(g);
        }
        if( !Utils.isStringEmpty(geneSynopsis) ) {

            HashMap noteDto = new HashMap();
            noteDto.put("note_type_name", "MOD_provided_gene_description");
            noteDto.put("free_text", geneSynopsis);
            noteDto.put("internal", false);

            List results = new ArrayList();
            results.add(noteDto);
            return results;
        }

        return null;
    }

    class GeneModel {
        public String created_by_curie = "RGD";
        public List cross_reference_dtos = null;
        public DataProviderDTO data_provider_dto = new DataProviderDTO();
        public String date_created;
        public String date_updated;
        public Map gcrp_cross_reference_dto = null; // CrossReferenceDTO
        public List gene_change_event_dtos = null; // GeneChangeEventSlotAnnotationDTO, LinkML v2.18.0+
        public Map gene_full_name_dto;
        public List gene_secondary_id_dtos = null;
        public Map gene_symbol_dto;
        public List gene_synonym_dtos = null;
        public Map gene_systematic_name_dto; // not used in RGD
        public String gene_type_curie;

        public boolean internal = false;

        // as of Jan 22, 2025: mod_entity_id or mod_internal_id should not be used
        public String primary_external_id = null;

        public List note_dtos = null;
        public Boolean obsolete = null;
        public String taxon_curie;
        public String updated_by_curie = null;
    }


    public void sort() {

        sort(gene_ingest_set);
    }

    void sort(List<GeneModel> list) {

        Collections.sort(list, new Comparator<GeneModel>() {
            @Override
            public int compare(GeneModel a1, GeneModel a2) {
                return a1.primary_external_id.compareToIgnoreCase(a2.primary_external_id);
            }
        });
    }
}
