package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.HighStakesDraftingAgent;
import com.noticedesk.api.agent.IndianKanoonClient;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.agent.ShortlistTitleAgent;
import com.noticedesk.api.agent.TemplateVariableAgent;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.learned.LearnedLibrary;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The one place the v7 stages are wired together: local text and anonymisation happen before
 * ({@link V7DraftPipelineService}); here CardShortlister + ShortlistTitleAgent inside IssueMatchingAgent,
 * DefectChecker / StageResolver / NoticeHeaderFacts / DemandTotals inside the pipeline, TemplateVariableAgent +
 * TemplateFillService, the Partial / NewIssue / HighStakes writers, CitationVerificationAgent, ReplyAssemblyService and
 * DraftCheckService. The website's draft run ({@link V7DraftPipelineService}) and the live test runners both build the
 * pipeline with {@link #build}, so production and the test bench run the same wiring.
 */
public final class V7PipelineWiring {

    private V7PipelineWiring() {}

    /**
     * Shared dependencies: {@code learnedLibrary} may be null (nothing saved); {@code ikClient} null = a default
     * IndianKanoon client.
     */
    public record Parts(AppProperties props, NamedParameterJdbcTemplate jdbc, ObjectMapper om, LlmFactory llmFactory,
                        ApiUsageLogService usage, CatalogueService catalogue, LearnedLibrary learnedLibrary,
                        IndianKanoonClient ikClient) {}

    public static V7DraftingPipelineService build(Parts p) {
        AppProperties props = p.props();
        ObjectMapper om = p.om();
        ApiUsageLogService usage = p.usage();
        LlmFactory llm = p.llmFactory();
        NamedParameterJdbcTemplate jdbc = p.jdbc();
        org.springframework.jdbc.core.JdbcTemplate plain = jdbc != null ? jdbc.getJdbcTemplate() : null;

        IssueMatchingAgent matchingAgent = new IssueMatchingAgent(llm, p.catalogue(), usage, props, jdbc, om);
        // required: without the title pass the shortlist uses labels only
        matchingAgent.setShortlistTitleAgent(new ShortlistTitleAgent(props, om, usage, llm));
        PartialDraftingAgent partialAgent = new PartialDraftingAgent(props, om, usage, llm);
        NewIssueDraftingAgent newIssueAgent = new NewIssueDraftingAgent(props, om, usage, llm);
        HighStakesDraftingAgent highStakesAgent = new HighStakesDraftingAgent(props, om, usage, llm);
        // one call per notice on the partial-drafting model: card-specific template variables from the notice text
        TemplateVariableAgent variableAgent = new TemplateVariableAgent(props, om, usage, llm, p.catalogue());

        IndianKanoonClient ikClient = p.ikClient() != null ? p.ikClient() : new IndianKanoonClient(om);
        CitationVerificationAgent citationAgent = new CitationVerificationAgent(om, props, usage, jdbc, ikClient);

        TemplateFillService fillService = new TemplateFillService(plain, props, om);
        if (p.learnedLibrary() != null) fillService.setLearnedLibrary(p.learnedLibrary());
        ReplyAssemblyService assemblyService = new ReplyAssemblyService(plain, props, om);
        DraftCheckService checkService = new DraftCheckService(jdbc);

        V7DraftingPipelineService pipeline = new V7DraftingPipelineService(
                matchingAgent, jdbc, om, fillService, assemblyService, checkService,
                partialAgent, newIssueAgent, highStakesAgent, citationAgent, variableAgent, props, usage);
        // required: built by hand, so Spring's setter injection does not run; without these the post-matching stage
        // correction (and the code defect card lookup) and the learned library silently never run
        pipeline.setCatalogueService(p.catalogue());
        if (p.learnedLibrary() != null) pipeline.setLearnedLibrary(p.learnedLibrary());
        // required for the same reason: issue_matches is row-level secured, and without a transaction the tenant set by
        // set_config(..., true) ends with its own statement, so every insert was refused (Postgres 42501, which Spring
        // reports as "bad SQL grammar")
        if (plain != null && plain.getDataSource() != null) {
            pipeline.setTransactionTemplate(new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(plain.getDataSource())));
        }
        return pipeline;
    }
}
